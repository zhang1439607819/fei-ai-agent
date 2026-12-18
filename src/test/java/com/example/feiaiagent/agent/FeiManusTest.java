package com.example.feiaiagent.agent;

import com.example.feiaiagent.agent.model.AgentState;
import com.example.feiaiagent.config.AgentProperties;
import com.example.feiaiagent.rag.Bm25Index;
import com.example.feiaiagent.rag.KnowledgeBaseService;
import com.example.feiaiagent.rag.MarkdownChunker;
import com.example.feiaiagent.tools.KnowledgeSearchTool;
import com.example.feiaiagent.tools.TerminateTool;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end deterministic test of FeiManus executing an enterprise Agentic RAG task
 * with Plan-and-Execute + KnowledgeSearchTool + citation grounded answer.
 */
class FeiManusTest {

    @Test
    void executesEnterpriseKnowledgeTaskWithPlanAndCitations() {
        AgentProperties props = new AgentProperties();
        KnowledgeBaseService kb = new KnowledgeBaseService(props, new MarkdownChunker(), new Bm25Index(), null);
        kb.ingestDocument(
                "云原生部署与SSE流式网关运维手册",
                "devops",
                "## Nginx SSE 配置\n必须设置 proxy_buffering off; 与 gzip off; 并配置 proxy_read_timeout 360s;",
                "test"
        );

        ToolCallback[] tools = ToolCallbacks.from(new KnowledgeSearchTool(kb), new TerminateTool());
        AtomicInteger calls = new AtomicInteger();

        ChatModel model = prompt -> {
            int step = calls.getAndIncrement();
            // Call 0: TaskPlanner JSON
            if (step == 0) {
                return new ChatResponse(List.of(new Generation(new AssistantMessage(
                        "{\"requiresPlan\":true,\"steps\":[{\"id\":1,\"title\":\"检索SSE网关规范\",\"toolHint\":\"searchKnowledgeBase\"},{\"id\":2,\"title\":\"汇总关键配置\",\"toolHint\":\"\"}]}"
                ))));
            }
            // Call 1: ReAct step 1 -> invoke searchKnowledgeBase
            if (step == 1) {
                return new ChatResponse(List.of(new Generation(AssistantMessage.builder()
                        .content("正在检索内部运维手册。")
                        .toolCalls(List.of(new AssistantMessage.ToolCall(
                                "kb-1", "function", "searchKnowledgeBase", "{\"query\":\"proxy_buffering off SSE\"}")))
                        .build())));
            }
            // Call 2: ReAct step 2 -> final cited answer
            return new ChatResponse(List.of(new Generation(new AssistantMessage(
                    "根据企业运维手册 [KB-1]，Nginx 代理 SSE 流式接口必须设置 `proxy_buffering off;`、`gzip off;` 以及 `proxy_read_timeout 360s;`。"
            ))));
        };

        FeiManus agent = new FeiManus(tools, model);
        String result = agent.run("请检索内部知识库，总结 Nginx 转发 SSE 流式接口的关键配置规范");

        assertNotNull(result);
        assertTrue(result.contains("[KB-1]"));
        assertTrue(result.contains("proxy_buffering off"));
        assertEquals(AgentState.FINISHED, agent.getState());
        assertNotNull(agent.getCurrentPlan());
        assertTrue(agent.getCurrentPlan().isRequiresPlan());
    }
}
