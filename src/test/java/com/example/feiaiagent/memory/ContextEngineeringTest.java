package com.example.feiaiagent.memory;

import com.example.feiaiagent.agent.ToolCallAgent;
import com.example.feiaiagent.agent.model.AgentState;
import com.example.feiaiagent.config.AgentProperties;
import com.example.feiaiagent.memory.model.RunAuditRecord;
import com.example.feiaiagent.memory.model.SessionRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.tool.ToolCallback;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies multi-turn session continuity, three-tier rolling summary compaction,
 * and oversized tool payload truncation + disk archiving with exact token savings.
 */
class ContextEngineeringTest {

    @Test
    void multiTurnSessionPersistsHistoryAndCompactsOverflowMessages() {
        AgentProperties props = new AgentProperties();
        props.getMemory().setWindowSize(6);
        props.getMemory().setMaxContextTokens(2500);

        HybridSessionStore store = new HybridSessionStore(props);
        ContextCompactionService compaction = new ContextCompactionService(props, store, (ChatModel) null);

        String sessionId = "sess-compaction-bench";
        // Simulate 14 turns (7 user + 7 assistant) with rich technical details
        for (int i = 1; i <= 7; i++) {
            store.appendMessage(sessionId, "run-" + i, "user",
                    "第 " + i + " 轮问题：请帮我分析微服务线程池隔离、Redis 缓存一致性和 pgvector HNSW 索引参数配置方案。");
            store.appendMessage(sessionId, "run-" + i, "assistant",
                    "第 " + i + " 轮详细建议：采用独立有界 ThreadPoolExecutor 隔离核心业务与工具调用；"
                            + "使用 Cache-Aside 模式在写入 PostgreSQL 后及时失效 Redis 缓存；"
                            + "向量检索结合 Okapi BM25 与 RRF 融合提升专有名词召回率。");
        }

        int rawTokens = store.getMessages(sessionId).stream().mapToInt(m -> m.estimatedTokens()).sum();
        ContextCompactionService.ContextAssembly assembly = compaction.prepareContext(sessionId);

        double reductionPct = rawTokens == 0 ? 0.0 : (100.0 * assembly.savedTokens() / rawTokens);
        System.out.printf("CONTEXT COMPACTION BENCHMARK -> rawTokens=%d, compactedMessages=%d, activeTokens=%d, savedTokens=%d (%.1f%%)%n",
                rawTokens, assembly.compactedMessageCount(), assembly.estimatedContextTokens(), assembly.savedTokens(), reductionPct);

        assertTrue(assembly.compactedMessageCount() >= 8);
        assertFalse(assembly.rollingSummary().isBlank());
        assertTrue(assembly.recentMessages().size() <= 6);
        assertTrue(assembly.savedTokens() > 0);

        SessionRecord persisted = store.findSession(sessionId).orElseThrow();
        assertEquals(assembly.rollingSummary(), persisted.rollingSummary());
    }

    @Test
    void toolOutputTruncatorArchivesFullPayloadAndReducesTokens(@TempDir Path tempDir) {
        ToolOutputTruncator truncator = new ToolOutputTruncator(1200, tempDir);
        StringBuilder hugeWebPage = new StringBuilder("网页标题：企业级微服务治理白皮书\n");
        for (int i = 0; i < 200; i++) {
            hugeWebPage.append("第 ").append(i).append(" 段正文：包含大量 HTML 导航栏、评论区与重复脚部内容用于测试上下文裁剪归档机制。\n");
        }
        hugeWebPage.append("结尾关键结论：downloadUrl: /files/pdf/sample/report.pdf");

        ToolOutputTruncator.TruncationResult res = truncator.truncateIfNeeded("run-trunc-1", "scrapeWebPage", hugeWebPage.toString());
        double savedPct = 100.0 * res.savedTokens() / TokenEstimator.estimate(hugeWebPage.toString());
        System.out.printf("TOOL TRUNCATION BENCHMARK -> originalChars=%d, finalChars=%d, savedTokens=%d (%.1f%%)%n",
                res.originalChars(), res.finalChars(), res.savedTokens(), savedPct);

        assertTrue(res.truncated());
        assertTrue(res.finalChars() < 1400);
        assertTrue(res.content().contains("企业级微服务治理白皮书"));
        assertTrue(res.content().contains("downloadUrl"));
        assertNotNull(res.archivePath());
        assertTrue(Files.isRegularFile(Path.of(res.archivePath())));
        assertTrue(savedPct >= 70.0);
    }

    @Test
    void agentCarriesMultiTurnHistoryAcrossRunsUsingSessionId() {
        AgentProperties props = new AgentProperties();
        HybridSessionStore store = new HybridSessionStore(props);
        ContextCompactionService compaction = new ContextCompactionService(props, store, (ChatModel) null);

        String sessionId = "sess-multi-turn-1";
        AtomicReference<List<String>> secondTurnUserMessages = new AtomicReference<>();

        ChatModel model = prompt -> {
            List<String> users = prompt.getInstructions().stream()
                    .filter(m -> m instanceof UserMessage)
                    .map(m -> m.getText())
                    .toList();
            secondTurnUserMessages.set(users);
            return new ChatResponse(List.of(new Generation(new AssistantMessage("收到：" + users.get(users.size() - 1)))));
        };

        // Turn 1
        ToolCallAgent turn1 = new ToolCallAgent(new ToolCallback[0]);
        turn1.setChatClient(ChatClient.builder(model).build());
        turn1.setSystemPrompt("test");
        turn1.setSessionId(sessionId);
        turn1.setSessionStore(store);
        turn1.setContextCompactionService(compaction);
        turn1.run("第一轮：记住我的项目叫 FeiAgent");
        assertEquals(AgentState.FINISHED, turn1.getState());

        // Turn 2 with same sessionId must automatically include Turn 1 message
        ToolCallAgent turn2 = new ToolCallAgent(new ToolCallback[0]);
        turn2.setChatClient(ChatClient.builder(model).build());
        turn2.setSystemPrompt("test");
        turn2.setSessionId(sessionId);
        turn2.setSessionStore(store);
        turn2.setContextCompactionService(compaction);
        turn2.run("第二轮：我的项目叫什么？");

        assertEquals(AgentState.FINISHED, turn2.getState());
        assertEquals(2, secondTurnUserMessages.get().size());
        assertTrue(secondTurnUserMessages.get().get(0).contains("FeiAgent"));

        List<RunAuditRecord> audits = store.listRuns(sessionId, 10);
        assertEquals(2, audits.size());
    }
}
