package com.example.feiaiagent.agent;
import com.example.feiaiagent.agent.ToolCallAgent;
import com.example.feiaiagent.agent.model.AgentState;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import reactor.core.publisher.Flux;
import java.util.*;
class StreamAgentRegressionTest {
 @org.junit.jupiter.api.Test
 void planningTextStreamsWithoutPrematureTermination() {
  ChatModel model = new ChatModel() {
   public ChatResponse call(Prompt p) { throw new AssertionError("must stream"); }
   public Flux<ChatResponse> stream(Prompt p) {
    return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("接下来")))),new ChatResponse(List.of(new Generation(new AssistantMessage("生成PDF")))));
   }
  };
  ToolCallAgent agent = new ToolCallAgent(new ToolCallback[0]);
  agent.setChatClient(ChatClient.builder(model).build());
  agent.setState(AgentState.RUNNING);
  agent.setSystemPrompt("test");
  agent.getMessageList().add(new UserMessage("generate pdf"));
  StringBuilder deltas = new StringBuilder();
  agent.setTextDeltaSink(deltas::append);
  if (agent.think()) throw new AssertionError("no tools expected");
  if (agent.getState()!=AgentState.RUNNING) throw new AssertionError("premature termination");
  if (!deltas.toString().equals("接下来生成PDF")) throw new AssertionError("text deltas missing: "+deltas);
  System.out.println("PASS: streams deltas; no-tool planning response does not terminate the task");
 }
 @org.junit.jupiter.api.Test
 void praiseEndsAfterOneResponseWithoutSyntheticUserMessages() {
  var calls = new java.util.concurrent.atomic.AtomicInteger();
  ChatModel model = prompt -> {
   calls.incrementAndGet();
   var users = prompt.getInstructions().stream().filter(message -> message instanceof UserMessage).toList();
   org.junit.jupiter.api.Assertions.assertEquals(1, users.size());
   org.junit.jupiter.api.Assertions.assertEquals("你做得不错，给你点赞", users.get(0).getText());
   return new ChatResponse(List.of(new Generation(new AssistantMessage("谢谢认可！"))));
  };
  var agent = new ToolCallAgent(new ToolCallback[0]);
  agent.setChatClient(ChatClient.builder(model).build());
  agent.setSystemPrompt("test"); agent.setNextStepPrompt("继续执行下一步");
  String answer = agent.run("你做得不错，给你点赞");
  org.junit.jupiter.api.Assertions.assertEquals(1, calls.get());
  org.junit.jupiter.api.Assertions.assertTrue(answer.contains("谢谢认可"));
  org.junit.jupiter.api.Assertions.assertEquals(AgentState.FINISHED, agent.getState());
 }

 @org.junit.jupiter.api.Test
 void clarificationAndPdfExplanationEndWithoutLooping() {
  for (String request : List.of("帮我生成PDF", "什么是PDF？", "PDF做得不错，谢谢")) {
   var calls = new java.util.concurrent.atomic.AtomicInteger();
   var agent = new ToolCallAgent(new ToolCallback[0]);
   agent.setChatClient(ChatClient.builder((ChatModel) prompt -> {
    calls.incrementAndGet();
    return new ChatResponse(List.of(new Generation(new AssistantMessage("请提供文档的主题？"))));
   }).build());
   agent.setSystemPrompt("test"); agent.setNextStepPrompt("继续");
   agent.run(request);
   org.junit.jupiter.api.Assertions.assertEquals(1, calls.get());
   org.junit.jupiter.api.Assertions.assertEquals(AgentState.FINISHED, agent.getState());
  }
  org.junit.jupiter.api.Assertions.assertFalse(PdfDeliveryRequirement.isRequested("什么是PDF？"));
  org.junit.jupiter.api.Assertions.assertFalse(PdfDeliveryRequirement.isRequested("PDF做得不错，谢谢"));
  org.junit.jupiter.api.Assertions.assertFalse(PdfDeliveryRequirement.isRequested("不要PDF，只给文字"));
  org.junit.jupiter.api.Assertions.assertTrue(PdfDeliveryRequirement.isRequested("推荐约会地点，以PDF形式发给我"));
 }

 @org.junit.jupiter.api.Test
 void repeatedPdfPlanningStopsAfterOneRecoveryInsteadOfTwentyTurns() {
  var calls = new java.util.concurrent.atomic.AtomicInteger();
  var agent = new ToolCallAgent(new ToolCallback[0]);
  agent.setChatClient(ChatClient.builder((ChatModel) prompt -> {
   calls.incrementAndGet();
   org.junit.jupiter.api.Assertions.assertEquals(1, prompt.getInstructions().stream().filter(m -> m instanceof UserMessage).count());
   return new ChatResponse(List.of(new Generation(new AssistantMessage("接下来我将生成PDF。"))));
  }).build());
  agent.setSystemPrompt("test"); agent.setNextStepPrompt("继续");
  String answer = agent.run("帮我生成PDF");
  org.junit.jupiter.api.Assertions.assertEquals(2, calls.get());
  org.junit.jupiter.api.Assertions.assertEquals(AgentState.ERROR, agent.getState());
  org.junit.jupiter.api.Assertions.assertTrue(answer.contains("没有可下载文件"));
 }

 @org.junit.jupiter.api.Test
 void modelErrorStopsRatherThanRepeatingFailedRequests() {
  var calls = new java.util.concurrent.atomic.AtomicInteger();
  var agent = new ToolCallAgent(new ToolCallback[0]);
  agent.setChatClient(ChatClient.builder((ChatModel) prompt -> { calls.incrementAndGet(); throw new IllegalStateException("offline"); }).build());
  agent.setSystemPrompt("test");
  agent.run("你好");
  org.junit.jupiter.api.Assertions.assertEquals(1, calls.get());
  org.junit.jupiter.api.Assertions.assertEquals(AgentState.ERROR, agent.getState());
 }

 @org.junit.jupiter.api.Test
 void toolTaskContinuesThenEndsWithItsFinalText() {
  var calls = new java.util.concurrent.atomic.AtomicInteger();
  ToolCallback tool = new ToolCallback() {
   public org.springframework.ai.tool.definition.ToolDefinition getToolDefinition() {
    return org.springframework.ai.tool.definition.ToolDefinition.builder().name("lookup").description("lookup")
       .inputSchema("{\"type\":\"object\",\"properties\":{}}").build();
   }
   public String call(String input) { return "已找到资料"; }
  };
  var agent = new ToolCallAgent(new ToolCallback[]{tool});
  agent.setChatClient(ChatClient.builder((ChatModel) prompt -> {
   org.junit.jupiter.api.Assertions.assertEquals(1, prompt.getInstructions().stream().filter(m -> m instanceof UserMessage).count());
   if (calls.getAndIncrement() == 0) return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("正在查询")
       .toolCalls(List.of(new AssistantMessage.ToolCall("1", "function", "lookup", "{}"))).build())));
   return new ChatResponse(List.of(new Generation(new AssistantMessage("这是查询结果。"))));
  }).build());
  agent.setSystemPrompt("test"); agent.setNextStepPrompt("内部执行提示");
  String answer = agent.run("查询资料");
  org.junit.jupiter.api.Assertions.assertEquals(2, calls.get());
  org.junit.jupiter.api.Assertions.assertTrue(answer.contains("这是查询结果"));
  org.junit.jupiter.api.Assertions.assertEquals(AgentState.FINISHED, agent.getState());
 }
}
