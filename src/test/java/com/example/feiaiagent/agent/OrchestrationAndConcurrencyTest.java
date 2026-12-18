package com.example.feiaiagent.agent;

import com.example.feiaiagent.agent.model.AgentState;
import com.example.feiaiagent.agent.model.TaskPlan;
import com.example.feiaiagent.memory.ToolOutputTruncator;
import com.example.feiaiagent.tools.ParallelToolExecutor;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies Plan-and-Execute routing, parallel multi-tool speedup & timeout isolation,
 * canonical LoopDetector, and cooperative RunCoordinator cancellation.
 */
class OrchestrationAndConcurrencyTest {

    private static ToolCallback delayedTool(String name, long delayMs, String response) {
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return ToolDefinition.builder()
                        .name(name)
                        .description("delayed tool")
                        .inputSchema("{\"type\":\"object\",\"properties\":{}}")
                        .build();
            }

            @Override
            public String call(String input) {
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return "Error: interrupted";
                }
                return response;
            }
        };
    }

    @Test
    void parallelToolExecutionSpeedsUpBatchAndPreservesOrder() {
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            ToolCallback[] tools = {
                    delayedTool("toolA", 250, "result-A"),
                    delayedTool("toolB", 250, "result-B"),
                    delayedTool("toolC", 250, "result-C")
            };
            ParallelToolExecutor executor = new ParallelToolExecutor(
                    tools, pool, true, 5, new LoopDetector(2), new ToolOutputTruncator(2500));

            List<AssistantMessage.ToolCall> batch = List.of(
                    new AssistantMessage.ToolCall("1", "function", "toolA", "{}"),
                    new AssistantMessage.ToolCall("2", "function", "toolB", "{}"),
                    new AssistantMessage.ToolCall("3", "function", "toolC", "{}")
            );

            ParallelToolExecutor.BatchExecutionResult result = executor.executeBatch("run-parallel", batch, null);
            System.out.printf("PARALLEL TOOL BENCHMARK -> 3x250ms tools completed in %d ms (parallel=%s)%n",
                    result.elapsedMs(), result.executedInParallel());

            assertTrue(result.executedInParallel());
            assertTrue(result.elapsedMs() < 600, "Parallel batch should finish much faster than 750ms serial, actual=" + result.elapsedMs());
            assertEquals(List.of("result-A", "result-B", "result-C"),
                    result.responses().stream().map(r -> r.responseData()).toList());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void perToolTimeoutIsolatesSlowToolWithoutBlockingSiblings() {
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            ToolCallback[] tools = {
                    delayedTool("fastTool", 50, "fast-ok"),
                    delayedTool("slowTool", 3500, "never-seen")
            };
            ParallelToolExecutor executor = new ParallelToolExecutor(
                    tools, pool, true, 1, new LoopDetector(2), new ToolOutputTruncator(2500));

            List<AssistantMessage.ToolCall> batch = List.of(
                    new AssistantMessage.ToolCall("1", "function", "fastTool", "{}"),
                    new AssistantMessage.ToolCall("2", "function", "slowTool", "{}")
            );
            ParallelToolExecutor.BatchExecutionResult result = executor.executeBatch("run-timeout", batch, null);
            assertEquals("fast-ok", result.responses().get(0).responseData());
            assertTrue(result.responses().get(1).responseData().contains("超时"));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void loopDetectorBlocksCanonicalRepeatsAndPingPongCycles() {
        LoopDetector detector = new LoopDetector(2);
        // Key order differs, canonical signature must match
        assertFalse(detector.recordAndCheck("searchWeb", "{\"b\":2,\"a\":1}").loopDetected());
        assertFalse(detector.recordAndCheck("searchWeb", "{\"a\":1, \"b\":2}").loopDetected());
        assertTrue(detector.recordAndCheck("searchWeb", "{\"a\":1,\"b\":2}").loopDetected());

        // Ping-pong A -> B -> A -> B
        LoopDetector pingPong = new LoopDetector(3);
        assertFalse(pingPong.recordAndCheck("toolA", "{\"q\":\"x\"}").loopDetected());
        assertFalse(pingPong.recordAndCheck("toolB", "{\"q\":\"y\"}").loopDetected());
        assertFalse(pingPong.recordAndCheck("toolA", "{\"q\":\"x\"}").loopDetected());
        assertTrue(pingPong.recordAndCheck("toolB", "{\"q\":\"y\"}").loopDetected());
    }

    @Test
    void taskPlannerSkipsGreetingsAndPlansComplexRequests() {
        TaskPlanner planner = new TaskPlanner(null);
        TaskPlan greeting = planner.createPlan("你好", List.of("searchKnowledgeBase", "searchWeb"));
        assertFalse(greeting.isRequiresPlan());

        TaskPlan complex = planner.createPlan("请检索内部架构规范，分析线程池隔离与 SSE 配置并生成 PDF 报告",
                List.of("searchKnowledgeBase", "searchWeb", "generatePDF"));
        assertTrue(complex.isRequiresPlan());
        assertTrue(complex.getSteps().size() >= 3);
        assertEquals(TaskPlan.StepStatus.IN_PROGRESS, complex.getSteps().get(0).getStatus());

        complex.completeMatchingStep("searchKnowledgeBase", false);
        assertEquals(TaskPlan.StepStatus.COMPLETED, complex.getSteps().get(0).getStatus());
    }

    @Test
    void cooperativeCancellationHaltsRunImmediatelyAndReleasesPermit() {
        RunCoordinator coordinator = new RunCoordinator(2);
        RunCoordinator.CancelToken token = coordinator.tryAcquire("run-cancel-1");
        assertNotNull(token);
        assertEquals(1, coordinator.activeCount());

        AtomicInteger modelCalls = new AtomicInteger();
        ChatModel model = prompt -> {
            int c = modelCalls.incrementAndGet();
            if (c == 1) {
                // Cancel during step 1 so step 2 must never execute
                coordinator.cancel("run-cancel-1");
                return new ChatResponse(List.of(new Generation(AssistantMessage.builder()
                        .content("第一步")
                        .toolCalls(List.of(new AssistantMessage.ToolCall("t1", "function", "fast", "{}")))
                        .build())));
            }
            throw new AssertionError("Cancelled agent must not call model again");
        };

        ToolCallAgent agent = new ToolCallAgent(new ToolCallback[]{delayedTool("fast", 10, "ok")});
        agent.setChatClient(ChatClient.builder(model).build());
        agent.setSystemPrompt("test");
        agent.setRunId("run-cancel-1");
        agent.setCancelToken(token);
        agent.run("执行任务");

        assertEquals(1, modelCalls.get());
        assertEquals(AgentState.CANCELLED, agent.getState());

        coordinator.release("run-cancel-1");
        assertEquals(0, coordinator.activeCount());
    }
}
