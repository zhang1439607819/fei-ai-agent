package com.example.feiaiagent.agent;

import cn.hutool.core.util.StrUtil;
import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatOptions;
import com.example.feiaiagent.agent.model.AgentState;
import com.example.feiaiagent.agent.model.TaskPlan;
import com.example.feiaiagent.memory.ToolOutputTruncator;
import com.example.feiaiagent.tools.DeliveryToolCallbacks;
import com.example.feiaiagent.tools.ParallelToolExecutor;
import com.example.feiaiagent.tools.ResilientToolCallback;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import reactor.core.Disposable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

/**
 * ReAct + Plan-and-Execute ToolCallAgent with:
 * - Hybrid planning & live step status tracking
 * - Parallel tool batch execution with per-tool timeout isolation
 * - LoopDetector guard against repeated/ping-pong calls
 * - ToolOutputTruncator for context window budgeting
 * - Reactive stream cancellation bound to CancelToken
 */
@EqualsAndHashCode(callSuper = true)
@Data
@Slf4j
public class ToolCallAgent extends ReactAgent {

    private int consecutiveTextOnlyTurns;
    private final ToolCallback[] availableTools;
    private ChatResponse toolCallChatResponse;
    private final ChatOptions chatOptions;

    // Advanced orchestration components (optional / configurable)
    private TaskPlanner taskPlanner;
    private boolean planningEnabled = false;
    private ExecutorService toolExecutorService;
    private boolean parallelToolExecution = true;
    private int toolTimeoutSeconds = 15;
    private LoopDetector loopDetector = new LoopDetector(2);
    private ToolOutputTruncator toolOutputTruncator = new ToolOutputTruncator(2500);

    public ToolCallAgent(ToolCallback[] availableTools) {
        super();
        this.availableTools = DeliveryToolCallbacks.wrap(availableTools,
                () -> PdfDeliveryRequirement.isRequested(originalRequest()));
        this.chatOptions = DashScopeChatOptions.builder()
                .internalToolExecutionEnabled(false)
                .build();
    }

    @Override
    protected void preparePlan(String userPrompt) {
        if (!planningEnabled || taskPlanner == null || isCancelled()) {
            return;
        }
        List<String> toolNames = Arrays.stream(availableTools)
                .map(t -> t.getToolDefinition().name())
                .toList();
        TaskPlan plan = taskPlanner.createPlan(userPrompt, toolNames);
        setCurrentPlan(plan);
    }

    @Override
    public boolean think() {
        if (isCancelled()) {
            setState(AgentState.CANCELLED);
            return false;
        }

        List<Message> messageList = getMessageList();
        String instructions = buildSystemInstructions(messageList);
        Prompt prompt = new Prompt(messageList, this.chatOptions);

        try {
            ChatResponse chatResponse;
            if (getTextDeltaSink() != null) {
                chatResponse = streamAndAggregateWithCancel(prompt, instructions);
                if (isCancelled()) {
                    setState(AgentState.CANCELLED);
                    return false;
                }
                if (chatResponse == null) throw new IllegalStateException("模型未返回有效响应");
            } else {
                chatResponse = getChatClient().prompt(prompt)
                        .system(instructions)
                        .toolCallbacks(availableTools)
                        .call()
                        .chatResponse();
            }

            this.toolCallChatResponse = chatResponse;
            AssistantMessage assistantMessage = chatResponse.getResult().getOutput();
            List<AssistantMessage.ToolCall> toolCallList = assistantMessage.getToolCalls();

            log.info("{} 思考完成，选择 {} 个工具", getName(), toolCallList.size());
            if (!toolCallList.isEmpty()) {
                String toolCallInfo = toolCallList.stream()
                        .map(tc -> String.format("工具：%s, 参数：%s", tc.name(), tc.arguments()))
                        .collect(Collectors.joining(" | "));
                log.info(toolCallInfo);
            }

            if (toolCallList.isEmpty()) {
                getMessageList().add(assistantMessage);
                completeTextOnlyTurn(assistantMessage.getText());
                return false;
            } else {
                consecutiveTextOnlyTurns = 0;
                return true;
            }
        } catch (Exception e) {
            if (isCancelled()) {
                setState(AgentState.CANCELLED);
                return false;
            }
            log.error("{} 的思考过程遇到异常: {}", getName(), e.getMessage());
            setState(AgentState.ERROR);
            String failure = "模型请求失败，本轮已停止，请稍后重试。";
            getMessageList().add(new AssistantMessage(failure));
            emitTextDelta(failure);
            return false;
        }
    }

    private String buildSystemInstructions(List<Message> messageList) {
        StringBuilder sb = new StringBuilder(StrUtil.nullToEmpty(getSystemPrompt()));
        if (StrUtil.isNotBlank(getRollingSummary())) {
            sb.append("\n\n【历史会话记忆摘要（已压缩早期对话）】\n").append(getRollingSummary());
        }
        if (getCurrentPlan() != null && getCurrentPlan().isRequiresPlan()) {
            sb.append("\n").append(getCurrentPlan().toPromptSection());
        }
        if (messageList.stream().anyMatch(message -> !(message instanceof UserMessage))
                && StrUtil.isNotBlank(getNextStepPrompt())) {
            sb.append("\n\n").append(getNextStepPrompt());
        }
        if (consecutiveTextOnlyTurns > 0) {
            sb.append("\n上一轮仅输出了计划。若仍需生成 PDF，请实际调用工具；")
                    .append("若需要用户补充信息，只问一个简洁问题并结束本轮，不要重复计划。");
        }
        return sb.toString();
    }

    /**
     * Streams LLM text deltas immediately while monitoring CancelToken so
     * cancelling a run disposes the upstream Flux subscription immediately.
     */
    private ChatResponse streamAndAggregateWithCancel(Prompt prompt, String instructions) throws InterruptedException {
        AtomicReference<ChatResponse> aggregated = new AtomicReference<>();
        AtomicReference<Throwable> streamError = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Disposable> subscriptionRef = new AtomicReference<>();

        var responses = getChatClient().prompt(prompt)
                .system(instructions)
                .toolCallbacks(availableTools)
                .stream()
                .chatResponse()
                .doOnNext(response -> {
                    if (isCancelled()) {
                        Disposable d = subscriptionRef.get();
                        if (d != null && !d.isDisposed()) d.dispose();
                        return;
                    }
                    if (response.getResult() != null) {
                        emitTextDelta(response.getResult().getOutput().getText());
                    }
                });

        Disposable disposable = new org.springframework.ai.chat.model.MessageAggregator()
                .aggregate(responses, aggregated::set)
                .subscribe(
                        ignored -> {},
                        err -> {
                            streamError.set(err);
                            done.countDown();
                        },
                        done::countDown
                );
        subscriptionRef.set(disposable);

        // Poll latch with short interval so cancellation disposes the reactive stream immediately
        while (!done.await(100, java.util.concurrent.TimeUnit.MILLISECONDS)) {
            if (isCancelled()) {
                disposable.dispose();
                return null;
            }
        }
        if (streamError.get() != null && !isCancelled()) {
            Throwable err = streamError.get();
            if (err instanceof RuntimeException re) throw re;
            throw new RuntimeException(err);
        }
        return aggregated.get();
    }

    private String originalRequest() {
        List<Message> messages = getMessageList();
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) instanceof UserMessage userMessage) {
                return userMessage.getText();
            }
        }
        return "";
    }

    private void completeTextOnlyTurn(String text) {
        consecutiveTextOnlyTurns++;
        boolean pdfPending = PdfDeliveryRequirement.isRequested(originalRequest())
                && getMessageList().stream()
                .filter(message -> message instanceof ToolResponseMessage)
                .map(message -> (ToolResponseMessage) message)
                .flatMap(message -> message.getResponses().stream())
                .noneMatch(response -> response.name().equals("generatePDF"));
        boolean clarification = text != null && text.matches("(?s).*(?:[？?]|请提供|请告知|请补充|请问).*");
        if (!pdfPending || clarification) {
            setState(AgentState.FINISHED);
        } else if (consecutiveTextOnlyTurns >= 2) {
            setState(AgentState.ERROR);
            String warning = "\n\n本轮未能实际生成 PDF，已停止重复尝试。以上仅为文字回复，没有可下载文件。";
            emitTextDelta(warning);
            getMessageList().add(new AssistantMessage(warning));
        }
    }

    @Override
    public String act() {
        if (isCancelled()) {
            setState(AgentState.CANCELLED);
            return "";
        }
        if (toolCallChatResponse == null || !toolCallChatResponse.hasToolCalls()) {
            return "没有工具需要调用";
        }

        AssistantMessage assistantMessage = toolCallChatResponse.getResult().getOutput();
        List<AssistantMessage.ToolCall> toolCalls = assistantMessage.getToolCalls();

        if (toolCalls.size() > 1 && parallelToolExecution) {
            emitStatus("正在并行执行 " + toolCalls.size() + " 个工具："
                    + toolCalls.stream().map(AssistantMessage.ToolCall::name).collect(Collectors.joining("、")));
        }

        ParallelToolExecutor executor = new ParallelToolExecutor(
                availableTools,
                toolExecutorService,
                parallelToolExecution,
                toolTimeoutSeconds,
                loopDetector,
                toolOutputTruncator
        );

        ParallelToolExecutor.BatchExecutionResult batch = executor.executeBatch(getRunId(), toolCalls, getCancelToken());
        addToolCalls(toolCalls.size());
        addSavedTokens(batch.savedTokens());

        // Append assistant tool-call message and tool responses to active conversation history
        List<Message> updatedHistory = new ArrayList<>(getMessageList());
        updatedHistory.add(assistantMessage);
        ToolResponseMessage toolResponseMessage = ToolResponseMessage.builder()
                .responses(batch.responses())
                .build();
        updatedHistory.add(toolResponseMessage);
        setMessageList(updatedHistory);

        boolean anyFailure = toolResponseMessage.getResponses().stream()
                .anyMatch(response -> ResilientToolCallback.isFailure(response.responseData()));
        if (anyFailure) {
            emitStatus("能力提示：部分工具调用失败或被防循环机制拦截，请注意正文中的核实说明。");
        }

        // Update Plan-and-Execute progress based on tool results
        if (getCurrentPlan() != null && getCurrentPlan().isRequiresPlan()) {
            for (ToolResponseMessage.ToolResponse resp : toolResponseMessage.getResponses()) {
                if (!"doTerminate".equals(resp.name())) {
                    getCurrentPlan().completeMatchingStep(resp.name(), ResilientToolCallback.isFailure(resp.responseData()));
                }
            }
        }

        boolean terminateToolCalled = toolResponseMessage.getResponses().stream()
                .anyMatch(response -> response.name().equals("doTerminate")
                        && !ResilientToolCallback.isFailure(response.responseData()));
        if (terminateToolCalled) {
            setState(AgentState.FINISHED);
        }

        String results = toolResponseMessage.getResponses().stream()
                .map(response -> "工具 " + response.name() + "返回的结果： " + response.responseData())
                .collect(Collectors.joining("\n"));
        log.info("工具批次执行完成 (parallel={}, elapsed={}ms, savedTokens={})",
                batch.executedInParallel(), batch.elapsedMs(), batch.savedTokens());
        return results;
    }
}
