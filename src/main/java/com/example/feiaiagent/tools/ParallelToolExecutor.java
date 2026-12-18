package com.example.feiaiagent.tools;

import com.example.feiaiagent.agent.LoopDetector;
import com.example.feiaiagent.agent.RunCoordinator;
import com.example.feiaiagent.memory.ToolOutputTruncator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.tool.ToolCallback;

import java.util.*;
import java.util.concurrent.*;

/**
 * Executes LLM-requested ToolCalls with:
 * - Parallel fan-out via bounded ExecutorService when multiple tools are requested in one step
 * - Per-tool timeout isolation (slow tool never stalls healthy siblings)
 * - LoopDetector guard against redundant/ping-pong calls
 * - ToolOutputTruncator to keep context budgets under control
 * - Cooperative CancelToken checks before and during execution
 */
@Slf4j
public class ParallelToolExecutor {

    private final Map<String, ToolCallback> toolMap;
    private final ExecutorService executorService;
    private final boolean parallelEnabled;
    private final int toolTimeoutSeconds;
    private final LoopDetector loopDetector;
    private final ToolOutputTruncator outputTruncator;

    public record BatchExecutionResult(
            List<ToolResponseMessage.ToolResponse> responses,
            int savedTokens,
            long elapsedMs,
            boolean executedInParallel
    ) {}

    public ParallelToolExecutor(ToolCallback[] availableTools,
                                ExecutorService executorService,
                                boolean parallelEnabled,
                                int toolTimeoutSeconds,
                                LoopDetector loopDetector,
                                ToolOutputTruncator outputTruncator) {
        this.toolMap = new LinkedHashMap<>();
        if (availableTools != null) {
            for (ToolCallback tool : availableTools) {
                this.toolMap.put(tool.getToolDefinition().name(), tool);
            }
        }
        this.executorService = executorService;
        this.parallelEnabled = parallelEnabled;
        this.toolTimeoutSeconds = Math.max(1, toolTimeoutSeconds);
        this.loopDetector = loopDetector;
        this.outputTruncator = outputTruncator;
    }

    public BatchExecutionResult executeBatch(String runId,
                                             List<AssistantMessage.ToolCall> toolCalls,
                                             RunCoordinator.CancelToken cancelToken) {
        long start = System.currentTimeMillis();
        if (toolCalls == null || toolCalls.isEmpty()) {
            return new BatchExecutionResult(List.of(), 0, 0L, false);
        }

        boolean runParallel = parallelEnabled && executorService != null && toolCalls.size() > 1;
        List<SingleOutcome> outcomes;

        if (runParallel) {
            List<CompletableFuture<SingleOutcome>> futures = new ArrayList<>(toolCalls.size());
            for (AssistantMessage.ToolCall call : toolCalls) {
                CompletableFuture<SingleOutcome> future = CompletableFuture
                        .supplyAsync(() -> executeSingle(runId, call, cancelToken), executorService)
                        .orTimeout(toolTimeoutSeconds, TimeUnit.SECONDS)
                        .exceptionally(ex -> timeoutOrErrorOutcome(call, ex));
                futures.add(future);
            }
            outcomes = new ArrayList<>(toolCalls.size());
            for (CompletableFuture<SingleOutcome> future : futures) {
                outcomes.add(future.join());
            }
        } else {
            outcomes = new ArrayList<>(toolCalls.size());
            for (AssistantMessage.ToolCall call : toolCalls) {
                if (executorService != null) {
                    CompletableFuture<SingleOutcome> future = CompletableFuture
                            .supplyAsync(() -> executeSingle(runId, call, cancelToken), executorService)
                            .orTimeout(toolTimeoutSeconds, TimeUnit.SECONDS)
                            .exceptionally(ex -> timeoutOrErrorOutcome(call, ex));
                    outcomes.add(future.join());
                } else {
                    outcomes.add(executeSingle(runId, call, cancelToken));
                }
            }
        }

        List<ToolResponseMessage.ToolResponse> responses = new ArrayList<>(outcomes.size());
        int totalSavedTokens = 0;
        for (SingleOutcome outcome : outcomes) {
            responses.add(outcome.response);
            totalSavedTokens += outcome.savedTokens;
        }
        long elapsed = System.currentTimeMillis() - start;
        return new BatchExecutionResult(responses, totalSavedTokens, elapsed, runParallel);
    }

    private SingleOutcome executeSingle(String runId,
                                        AssistantMessage.ToolCall call,
                                        RunCoordinator.CancelToken cancelToken) {
        String name = call.name();
        String args = call.arguments() == null ? "{}" : call.arguments();

        if (cancelToken != null && cancelToken.isCancelled()) {
            return new SingleOutcome(
                    new ToolResponseMessage.ToolResponse(call.id(), name, "Error: 任务已被用户取消，跳过工具执行。"),
                    0
            );
        }

        if (loopDetector != null) {
            LoopDetector.CheckResult check = loopDetector.recordAndCheck(name, args);
            if (check.loopDetected()) {
                log.warn("LoopDetector intercepted tool '{}' with signature {}", name, check.signature());
                return new SingleOutcome(
                        new ToolResponseMessage.ToolResponse(call.id(), name, check.message()),
                        0
                );
            }
        }

        ToolCallback callback = toolMap.get(name);
        if (callback == null) {
            return new SingleOutcome(
                    new ToolResponseMessage.ToolResponse(call.id(), name, "Error: 未注册的工具 " + name),
                    0
            );
        }

        String rawResult;
        try {
            rawResult = callback.call(args);
        } catch (Exception e) {
            rawResult = "Error: 工具 " + name + " 执行异常（" + e.getClass().getSimpleName() + "）。";
        }

        if (outputTruncator != null && !"generatePDF".equals(name)) {
            ToolOutputTruncator.TruncationResult truncated = outputTruncator.truncateIfNeeded(runId, name, rawResult);
            return new SingleOutcome(
                    new ToolResponseMessage.ToolResponse(call.id(), name, truncated.content()),
                    truncated.savedTokens()
            );
        }

        return new SingleOutcome(new ToolResponseMessage.ToolResponse(call.id(), name, rawResult), 0);
    }

    private SingleOutcome timeoutOrErrorOutcome(AssistantMessage.ToolCall call, Throwable ex) {
        Throwable cause = ex instanceof CompletionException && ex.getCause() != null ? ex.getCause() : ex;
        String msg;
        if (cause instanceof TimeoutException) {
            msg = "Error: 工具 " + call.name() + " 执行超时（超过 " + toolTimeoutSeconds
                    + " 秒）。请切换其他可用工具或基于已有信息继续完成交付。";
        } else {
            msg = "Error: 工具 " + call.name() + " 并发执行失败（" + cause.getClass().getSimpleName() + "）。";
        }
        return new SingleOutcome(new ToolResponseMessage.ToolResponse(call.id(), call.name(), msg), 0);
    }

    private record SingleOutcome(ToolResponseMessage.ToolResponse response, int savedTokens) {}
}
