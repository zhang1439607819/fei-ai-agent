package com.example.feiaiagent.agent;

import cn.hutool.core.util.StrUtil;
import com.example.feiaiagent.agent.model.AgentState;
import com.example.feiaiagent.agent.model.TaskPlan;
import com.example.feiaiagent.memory.ContextCompactionService;
import com.example.feiaiagent.memory.SessionStore;
import com.example.feiaiagent.memory.model.RunAuditRecord;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

/**
 * Abstract base Agent managing execution lifecycle, state transitions,
 * multi-turn context assembly, bounded thread-pool execution, cooperative cancellation,
 * and structured SSE streaming (meta / plan / status / text / tool / metrics).
 */
@Data
@Slf4j
public abstract class BaseAgent {

    private static final ObjectMapper JSON = new ObjectMapper();

    // Streaming sinks
    private Consumer<String> textDeltaSink;
    private Consumer<String> statusSink;
    private Consumer<String> planSink;
    private Consumer<String> metricsSink;
    private Consumer<String> metaSink;

    // Identity & prompts
    private String name;
    private String systemPrompt;
    private String nextStepPrompt;

    // Execution identifiers & multi-turn session state
    private String runId = UUID.randomUUID().toString();
    private String sessionId;
    private String rollingSummary = "";
    private TaskPlan currentPlan;

    // Lifecycle & bounds
    private volatile AgentState state = AgentState.IDLE;
    private int currentStep = 0;
    private int maxSteps = 15;
    private int savedTokens = 0;
    private int toolCallCount = 0;

    // LLM client & active message buffer
    private ChatClient chatClient;
    private List<Message> messageList = new ArrayList<>();
    private final StringBuilder streamedAnswerBuffer = new StringBuilder();

    // Infrastructure hooks (optional so lightweight unit tests work without Spring)
    private ExecutorService taskExecutor;
    private RunCoordinator runCoordinator;
    private RunCoordinator.CancelToken cancelToken;
    private SessionStore sessionStore;
    private ContextCompactionService contextCompactionService;

    protected void emitStatus(String status) {
        if (statusSink != null && status != null) statusSink.accept(status);
    }

    protected void emitTextDelta(String text) {
        if (text != null && !text.isEmpty()) {
            streamedAnswerBuffer.append(text);
            if (textDeltaSink != null) textDeltaSink.accept(text);
        }
    }

    protected void emitPlan(TaskPlan plan) {
        if (planSink != null && plan != null) {
            planSink.accept(plan.toJson());
        }
    }

    protected void emitMetrics(Map<String, Object> metrics) {
        if (metricsSink != null && metrics != null) {
            try {
                metricsSink.accept(JSON.writeValueAsString(metrics));
            } catch (Exception ignored) {
            }
        }
    }

    protected void emitMeta(Map<String, Object> meta) {
        if (metaSink != null && meta != null) {
            try {
                metaSink.accept(JSON.writeValueAsString(meta));
            } catch (Exception ignored) {
            }
        }
    }

    public boolean isCancelled() {
        return state == AgentState.CANCELLED || (cancelToken != null && cancelToken.isCancelled());
    }

    public void addSavedTokens(int delta) {
        if (delta > 0) this.savedTokens += delta;
    }

    public void addToolCalls(int delta) {
        if (delta > 0) this.toolCallCount += delta;
    }

    /** Hook for subclasses to prepare a Plan-and-Execute TaskPlan prior to the step loop. */
    protected void preparePlan(String userPrompt) {
        // Default no-op
    }

    /** Synchronous execution entry point (used by tests and batch callers). */
    public String run(String userPrompt) {
        if (this.state != AgentState.IDLE) {
            throw new RuntimeException("Cannot run agent from state: " + this.state);
        }
        if (StrUtil.isBlank(userPrompt)) {
            throw new RuntimeException("Cannot run agent with empty user prompt");
        }

        Instant startedAt = Instant.now();
        this.state = AgentState.RUNNING;
        loadSessionContextIfPresent();
        messageList.add(new UserMessage(userPrompt));
        preparePlan(userPrompt);

        List<String> results = new ArrayList<>();
        String errorMessage = null;

        try {
            for (int i = 0; i < maxSteps && state == AgentState.RUNNING; i++) {
                if (isCancelled()) {
                    state = AgentState.CANCELLED;
                    results.add("Cancelled: 任务已中止");
                    break;
                }
                int stepNumber = i + 1;
                currentStep = stepNumber;
                log.info("Executing step {}/{} (runId={})", stepNumber, maxSteps, runId);

                String stepResult = step();
                String result = "Step " + stepNumber + ": " + stepResult;
                results.add(result);
            }

            if (state == AgentState.RUNNING && currentStep >= maxSteps) {
                state = AgentState.FINISHED;
                results.add("Terminated: Reached max steps(" + maxSteps + ")");
            }
            if (state == AgentState.FINISHED && currentPlan != null) {
                currentPlan.markAllCompleted();
            }
            return String.join("\n", results);
        } catch (Exception e) {
            state = AgentState.ERROR;
            errorMessage = e.getMessage();
            log.error("Error executing agent runId={}", runId, e);
            return "执行错误: " + e.getMessage();
        } finally {
            persistTurnAndAudit(userPrompt, startedAt, errorMessage);
            this.clearup();
        }
    }

    /** Streaming execution entry point with bounded thread pool, real cancellation, and SSE events. */
    public SseEmitter runStream(String userPrompt) {
        SseEmitter sseEmitter = new SseEmitter(300000L);
        this.metaSink = payload -> sendSseEvent(sseEmitter, "meta", payload);
        this.planSink = payload -> sendSseEvent(sseEmitter, "plan", payload);
        this.statusSink = status -> sendSseEvent(sseEmitter, "status", status);
        this.textDeltaSink = text -> sendSseEvent(sseEmitter, "text", text);
        this.metricsSink = payload -> sendSseEvent(sseEmitter, "metrics", payload);

        if (runCoordinator != null) {
            this.cancelToken = runCoordinator.tryAcquire(runId);
            if (this.cancelToken == null) {
                try {
                    sseEmitter.send(SseEmitter.event().name("status").data("系统当前并发任务已满，请稍后重试"));
                    sseEmitter.send(SseEmitter.event().name("text").data("当前并发执行任务数已达上限，请稍后再试。"));
                    sseEmitter.complete();
                } catch (IOException ignored) {
                }
                return sseEmitter;
            }
        }

        Runnable execution = () -> executeStreamLoop(userPrompt, sseEmitter);

        try {
            if (taskExecutor != null) {
                taskExecutor.submit(execution);
            } else {
                CompletableFuture.runAsync(execution);
            }
        } catch (RejectedExecutionException rejected) {
            releaseRunPermit();
            try {
                sseEmitter.send(SseEmitter.event().name("status").data("任务队列繁忙，请稍后重试"));
                sseEmitter.complete();
            } catch (IOException ignored) {
            }
            return sseEmitter;
        }

        // Cooperative cancellation whenever client disconnects or SSE times out
        sseEmitter.onTimeout(() -> {
            log.warn("SSE connection timeout (runId={})", runId);
            triggerCancel();
            this.clearup();
        });
        sseEmitter.onError(ex -> {
            log.debug("SSE client error/disconnect (runId={}): {}", runId, ex.getMessage());
            triggerCancel();
        });
        sseEmitter.onCompletion(() -> {
            if (this.state == AgentState.RUNNING) {
                triggerCancel();
            }
            this.clearup();
            log.info("SSE connection completed (runId={}, finalState={})", runId, state);
        });

        return sseEmitter;
    }

    private void executeStreamLoop(String userPrompt, SseEmitter sseEmitter) {
        Instant startedAt = Instant.now();
        String errorMessage = null;
        try {
            emitMeta(Map.of(
                    "runId", runId,
                    "sessionId", sessionId == null ? "" : sessionId
            ));
            emitStatus("已连接，智能体正在准备任务上下文");

            if (this.state != AgentState.IDLE) {
                sendSseEvent(sseEmitter, "text", "Error, cannot run agent from state: " + this.state);
                sseEmitter.complete();
                return;
            }
            if (StrUtil.isBlank(userPrompt)) {
                sendSseEvent(sseEmitter, "text", "Error, cannot run agent with empty user prompt");
                sseEmitter.complete();
                return;
            }

            this.state = AgentState.RUNNING;
            loadSessionContextIfPresent();
            messageList.add(new UserMessage(userPrompt));

            if (!isCancelled()) {
                emitStatus("正在分析任务复杂度并生成执行计划");
                preparePlan(userPrompt);
                if (currentPlan != null && currentPlan.isRequiresPlan()) {
                    emitPlan(currentPlan);
                }
            }

            for (int i = 0; i < maxSteps && state == AgentState.RUNNING; i++) {
                if (isCancelled()) {
                    this.state = AgentState.CANCELLED;
                    emitStatus("任务已中止");
                    break;
                }
                int stepNumber = i + 1;
                currentStep = stepNumber;
                log.info("Executing step {}/{} (runId={})", stepNumber, maxSteps, runId);

                emitStatus("正在执行第 " + stepNumber + " 步，等待模型或工具响应");
                String stepResult = step();

                if (isCancelled()) {
                    this.state = AgentState.CANCELLED;
                    emitStatus("任务已中止");
                    break;
                }

                if (StrUtil.isNotBlank(stepResult)) {
                    sendSseEvent(sseEmitter, "tool", "Step " + stepNumber + ": " + stepResult);
                }
                if (currentPlan != null && currentPlan.isRequiresPlan()) {
                    emitPlan(currentPlan);
                }
            }

            if (state == AgentState.RUNNING && currentStep >= maxSteps) {
                state = AgentState.FINISHED;
                sendSseEvent(sseEmitter, "status", "已达到最大执行步数 (" + maxSteps + ")");
            }
            if (state == AgentState.FINISHED && currentPlan != null && currentPlan.isRequiresPlan()) {
                currentPlan.markAllCompleted();
                emitPlan(currentPlan);
            }

            long latencyMs = Math.max(0L, Instant.now().toEpochMilli() - startedAt.toEpochMilli());
            emitMetrics(Map.of(
                    "runId", runId,
                    "sessionId", sessionId == null ? "" : sessionId,
                    "status", state.name(),
                    "steps", currentStep,
                    "toolCalls", toolCallCount,
                    "savedTokens", savedTokens,
                    "latencyMs", latencyMs
            ));

            sseEmitter.complete();
        } catch (Exception e) {
            if (isCancelled()) {
                this.state = AgentState.CANCELLED;
                log.info("Agent run {} stopped due to cancellation", runId);
            } else {
                this.state = AgentState.ERROR;
                errorMessage = e.getMessage();
                log.error("Error executing agent runId={}", runId, e);
                try {
                    sseEmitter.send(SseEmitter.event().name("text").data("执行异常：" + e.getMessage()));
                    sseEmitter.complete();
                } catch (Exception ignored) {
                }
            }
        } finally {
            persistTurnAndAudit(userPrompt, startedAt, errorMessage);
            releaseRunPermit();
            this.clearup();
        }
    }

    private void loadSessionContextIfPresent() {
        if (StrUtil.isBlank(sessionId) || contextCompactionService == null) return;
        try {
            ContextCompactionService.ContextAssembly assembly = contextCompactionService.prepareContext(sessionId);
            this.rollingSummary = assembly.rollingSummary();
            this.addSavedTokens(assembly.savedTokens());
            if (!assembly.recentMessages().isEmpty()) {
                messageList.addAll(assembly.recentMessages());
            }
            if (assembly.compactedMessageCount() > 0) {
                emitStatus("上下文工程：已自动压缩 " + assembly.compactedMessageCount()
                        + " 条早期消息，节省约 " + assembly.savedTokens() + " tokens");
            }
        } catch (Exception e) {
            log.warn("Failed to load session context for session {}: {}", sessionId, e.getMessage());
        }
    }

    private void persistTurnAndAudit(String userPrompt, Instant startedAt, String errorMessage) {
        if (sessionStore == null || StrUtil.isBlank(sessionId)) return;
        try {
            sessionStore.appendMessage(sessionId, runId, "user", userPrompt);
            String assistantReply = resolveFinalAssistantReply();
            if (StrUtil.isNotBlank(assistantReply)) {
                sessionStore.appendMessage(sessionId, runId, "assistant", assistantReply);
            }
            Instant finishedAt = Instant.now();
            long latencyMs = Math.max(0L, finishedAt.toEpochMilli() - startedAt.toEpochMilli());
            RunAuditRecord audit = new RunAuditRecord(
                    runId,
                    sessionId,
                    userPrompt,
                    state.name(),
                    currentPlan == null ? null : currentPlan.toJson(),
                    currentStep,
                    toolCallCount,
                    savedTokens,
                    latencyMs,
                    errorMessage,
                    startedAt,
                    finishedAt
            );
            sessionStore.saveRunAudit(audit);
        } catch (Exception e) {
            log.warn("Failed to persist session turn/audit for runId={}: {}", runId, e.getMessage());
        }
    }

    private String resolveFinalAssistantReply() {
        for (int i = messageList.size() - 1; i >= 0; i--) {
            Message msg = messageList.get(i);
            if (msg instanceof AssistantMessage am && StrUtil.isNotBlank(am.getText())) {
                return am.getText();
            }
        }
        return streamedAnswerBuffer.toString();
    }

    private void triggerCancel() {
        this.state = AgentState.CANCELLED;
        if (this.cancelToken != null) {
            this.cancelToken.cancel();
        }
    }

    private void releaseRunPermit() {
        if (runCoordinator != null) {
            runCoordinator.release(runId);
        }
    }

    private void sendSseEvent(SseEmitter emitter, String eventName, String data) {
        if (isCancelled()) return;
        try {
            emitter.send(SseEmitter.event().name(eventName).data(data));
        } catch (IOException e) {
            triggerCancel();
            throw new java.io.UncheckedIOException(e);
        }
    }

    public abstract String step();

    protected void clearup() {
        // Subclasses may override to release resources
    }
}
