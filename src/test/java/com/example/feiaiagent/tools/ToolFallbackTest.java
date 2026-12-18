package com.example.feiaiagent.tools;

import com.example.feiaiagent.agent.ToolCallAgent;
import com.example.feiaiagent.agent.model.AgentState;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.ResolvableType;
import io.modelcontextprotocol.client.McpSyncClient;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class ToolFallbackTest {
    private static ToolCallback broken(String name, AtomicInteger calls) {
        return new ToolCallback() {
            public ToolDefinition getToolDefinition() {
                return ToolDefinition.builder().name(name).description("unavailable dependency").inputSchema("{\"type\":\"object\",\"properties\":{}}").build();
            }
            public String call(String input) { calls.incrementAndGet(); throw new IllegalStateException("unavailable"); }
        };
    }
    @Test void limitsFailuresAndDoesNotLeakStateToNextConversation() {
        AtomicInteger calls = new AtomicInteger();
        ToolCallback broken = broken("searchWeb", calls);
        var guarded = new ResilientToolCallback(broken);
        for (int i = 0; i < 5; i++) assertTrue(guarded.call("{}").contains("参考"));
        assertEquals(2, calls.get());
        new ResilientToolCallback(broken).call("{}");
        assertEquals(3, calls.get());
    }
    @Test void availableMcpAugmentsRatherThanReplacesLocalTools() {
        var local = broken("local", new AtomicInteger());
        var remote = broken("maps", new AtomicInteger());
        var duplicate = broken("local", new AtomicInteger());
        var merged = OptionalMcpTools.merge(new ToolCallback[]{local}, List.<ToolCallback[]>of(new ToolCallback[]{remote, duplicate}));
        assertEquals(Set.of("local", "maps"), Arrays.stream(merged).map(t -> t.getToolDefinition().name()).collect(java.util.stream.Collectors.toSet()));
        assertEquals(2, merged.length);
    }

    @Test void unreachableMcpDoesNotRemoveLocalTools() {
        var transport = new io.modelcontextprotocol.spec.McpClientTransport() {
            public reactor.core.publisher.Mono<Void> connect(java.util.function.Function<reactor.core.publisher.Mono<io.modelcontextprotocol.spec.McpSchema.JSONRPCMessage>, reactor.core.publisher.Mono<io.modelcontextprotocol.spec.McpSchema.JSONRPCMessage>> handler) {
                return reactor.core.publisher.Mono.error(new IllegalStateException("server unavailable"));
            }
            public reactor.core.publisher.Mono<Void> closeGracefully() { return reactor.core.publisher.Mono.empty(); }
            public reactor.core.publisher.Mono<Void> sendMessage(io.modelcontextprotocol.spec.McpSchema.JSONRPCMessage message) { return reactor.core.publisher.Mono.error(new IllegalStateException("offline")); }
            public <T> T unmarshalFrom(Object value, io.modelcontextprotocol.json.TypeRef<T> type) { throw new UnsupportedOperationException(); }
        };
        try (var context = new GenericApplicationContext()) {
            context.refresh();
            var registry = new OptionalMcpTools(new ToolCallback[]{broken("local", new AtomicInteger())}, context.getBeanProvider(ResolvableType.forClassWithGenerics(List.class, McpSyncClient.class)));
            try (var client = io.modelcontextprotocol.client.McpClient.sync(transport)
                    .initializationTimeout(java.time.Duration.ofMillis(100)).requestTimeout(java.time.Duration.ofMillis(100)).build()) {
                assertDoesNotThrow(() -> registry.connect(client));
                assertEquals("local", registry.getToolCallbacks()[0].getToolDefinition().name());
            } finally { registry.close(); }
        }
    }

    @Test void pdfFailureStillAllowsStreamingChatDelivery() {
        var pdf = new ResilientToolCallback(broken("generatePDF", new AtomicInteger()));
        var terminate = ToolCallbacks.from(new TerminateTool())[0];
        var agent = new ToolCallAgent(new ToolCallback[]{pdf, terminate});
        AtomicInteger step = new AtomicInteger();
        ChatModel model = new ChatModel() {
            public ChatResponse call(Prompt prompt) { throw new AssertionError("must stream"); }
            public reactor.core.publisher.Flux<ChatResponse> stream(Prompt prompt) {
                boolean first = step.getAndIncrement() == 0;
                return reactor.core.publisher.Flux.just(new ChatResponse(List.of(new Generation(AssistantMessage.builder()
                    .content(first ? "正在尝试生成参考版文件。" : "PDF生成失败，以下直接交付参考正文：建议公园散步，地点和距离未核实。")
                    .toolCalls(List.of(new AssistantMessage.ToolCall(first ? "pdf" : "end", "function", first ? "generatePDF" : "doTerminate", "{}"))).build()))));
            }
        };
        agent.setChatClient(ChatClient.builder(model).build());
        agent.setSystemPrompt("test");
        agent.setState(AgentState.RUNNING);
        agent.getMessageList().add(new UserMessage("生成PDF"));
        StringBuilder displayed = new StringBuilder();
        agent.setTextDeltaSink(displayed::append);
        assertTrue(agent.think()); assertTrue(agent.act().contains("Error"));
        assertEquals(AgentState.RUNNING, agent.getState());
        assertTrue(agent.think()); agent.act();
        assertTrue(displayed.toString().contains("以下直接交付参考正文"));
        assertEquals(AgentState.FINISHED, agent.getState());
    }

    @Test void noMcpStillDeliversPdfAfterSearchFailure() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        ToolCallback[] local = ToolCallbacks.from(new PDFGenerationTool(), new TerminateTool());
        ToolCallback[] tools = {local[0], local[1], broken("searchWeb", calls)};
        try (var context = new GenericApplicationContext()) {
            context.refresh();
            var registry = new OptionalMcpTools(tools, context.getBeanProvider(ResolvableType.forClassWithGenerics(List.class, McpSyncClient.class)));
            try {
                assertEquals(3, registry.getToolCallbacks().length);
                ToolCallAgent agent = new ToolCallAgent(registry.getToolCallbacks());
                String[] names = {"searchWeb", "searchWeb", "searchWeb", "doTerminate", "generatePDF", "doTerminate"};
                AtomicInteger step = new AtomicInteger();
                ChatModel model = prompt -> {
                    int index = step.getAndIncrement();
                    String args = names[index].equals("generatePDF")
                            ? "{\"fileName\":\"参考版.pdf\",\"content\":\"参考版：地点和距离未核实。建议选择公园散步或咖啡聊天，出行前确认位置。\"}" : "{}";
                    return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("参考版交付")
                            .toolCalls(List.of(new AssistantMessage.ToolCall("call"+index, "function", names[index], args))).build())));
                };
                agent.setChatClient(ChatClient.builder(model).build());
                agent.setSystemPrompt("test");
                agent.setState(AgentState.RUNNING);
                agent.getMessageList().add(new UserMessage("请生成 PDF"));
                String pdfResult = null;
                for (int i = 0; i < names.length; i++) {
                    assertTrue(agent.think());
                    String result = agent.act();
                    if (i == 3) assertEquals(AgentState.RUNNING, agent.getState(), "must not terminate before PDF attempt");
                    if (i == 4) pdfResult = result;
                }
                assertEquals(2, calls.get(), "third search must not invoke dependency");
                assertEquals(AgentState.FINISHED, agent.getState());
                assertNotNull(pdfResult);
                assertTrue(pdfResult.contains("PDF generated successfully"), pdfResult);
                var matcher = java.util.regex.Pattern.compile("/files/pdf/([a-f0-9-]+)/([^\\s\"\\\\]+)").matcher(pdfResult);
                assertTrue(matcher.find());
                var download = new com.example.feiaiagent.controller.FileController().download(matcher.group(1),
                        java.net.URLDecoder.decode(matcher.group(2), java.nio.charset.StandardCharsets.UTF_8));
                assertEquals(200, download.getStatusCode().value());
                try (var pdf = new com.itextpdf.kernel.pdf.PdfDocument(new com.itextpdf.kernel.pdf.PdfReader(download.getBody().getInputStream()))) {
                    assertTrue(com.itextpdf.kernel.pdf.canvas.parser.PdfTextExtractor.getTextFromPage(pdf.getPage(1)).contains("未核实"));
                }
                var file = download.getBody().getFile().toPath();
                java.nio.file.Files.delete(file); java.nio.file.Files.delete(file.getParent());
            } finally { registry.close(); }
        }
    }
}
