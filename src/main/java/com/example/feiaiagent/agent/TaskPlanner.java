package com.example.feiaiagent.agent;

import com.example.feiaiagent.agent.model.TaskPlan;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Plan-and-Execute Router & Planner.
 * Routes trivial greetings/clarifications directly to single-turn response (zero extra latency),
 * while generating structured multi-step TaskPlans for complex knowledge/research/PDF tasks.
 */
@Slf4j
public class TaskPlanner {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern JSON_BLOCK = Pattern.compile("\\{[\\s\\S]*\\}");

    private final ChatModel chatModel;

    public TaskPlanner(ChatModel chatModel) {
        this.chatModel = chatModel;
    }

    public boolean shouldPlan(String userPrompt) {
        if (userPrompt == null) return false;
        String text = userPrompt.trim();
        if (text.length() < 10) return false;
        // Bypass planning for pure greetings, praise, or thanks
        if (text.matches("^(你好|您好|hi|hello|谢谢|感谢|点赞|不错|很好|辛苦了|再见|拜拜)[！!。.~，,\\s]*$")) {
            return false;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        // Trigger structured plan for multi-step/tool-oriented intents
        return lower.contains("pdf") || lower.contains("报告") || lower.contains("方案")
                || lower.contains("对比") || lower.contains("调研") || lower.contains("汇总")
                || lower.contains("检索") || lower.contains("搜索") || lower.contains("查一下")
                || lower.contains("查询") || lower.contains("规范") || lower.contains("手册")
                || lower.contains("知识库") || lower.contains("生成") || lower.contains("分析")
                || text.length() >= 35;
    }

    public TaskPlan createPlan(String userPrompt, List<String> availableToolNames) {
        if (!shouldPlan(userPrompt)) {
            return TaskPlan.directAnswer(userPrompt);
        }

        if (chatModel != null) {
            try {
                String prompt = """
                        你是一个企业级 AI Agent 任务规划器。请根据用户需求与可用工具列表，制定简洁的 2 到 4 步执行计划。
                        可用工具：%s
                        用户需求：%s

                        只输出严格 JSON（不要 Markdown 代码块，不要解释文字），格式如下：
                        {"requiresPlan":true,"steps":[{"id":1,"title":"步骤标题","toolHint":"工具名或空字符串"}]}
                        若需求为闲聊或无需工具的简单问答，输出 {"requiresPlan":false,"steps":[]}。
                        """.formatted(String.join(", ", availableToolNames), userPrompt);

                String raw = ChatClient.builder(chatModel).build()
                        .prompt()
                        .user(prompt)
                        .call()
                        .content();

                TaskPlan parsed = parsePlan(userPrompt, raw);
                if (parsed != null) {
                    if (parsed.isRequiresPlan() && !parsed.getSteps().isEmpty()) {
                        parsed.markNextInProgress();
                    }
                    return parsed;
                }
            } catch (Exception e) {
                log.debug("LLM planner degraded to heuristic plan ({})", e.getClass().getSimpleName());
            }
        }

        return heuristicPlan(userPrompt, availableToolNames);
    }

    private TaskPlan parsePlan(String goal, String raw) {
        if (raw == null || raw.isBlank()) return null;
        Matcher matcher = JSON_BLOCK.matcher(raw);
        if (!matcher.find()) return null;
        try {
            JsonNode root = MAPPER.readTree(matcher.group());
            boolean requiresPlan = root.path("requiresPlan").asBoolean(true);
            JsonNode stepsNode = root.path("steps");
            if (!requiresPlan || !stepsNode.isArray() || stepsNode.isEmpty()) {
                return TaskPlan.directAnswer(goal);
            }
            List<TaskPlan.PlanStep> steps = new ArrayList<>();
            int idx = 1;
            for (JsonNode node : stepsNode) {
                String title = node.path("title").asText("").trim();
                if (title.isEmpty()) continue;
                String hint = node.path("toolHint").asText("").trim();
                steps.add(new TaskPlan.PlanStep(idx++, title, hint, TaskPlan.StepStatus.PENDING));
                if (steps.size() >= 5) break;
            }
            if (steps.isEmpty()) return TaskPlan.directAnswer(goal);
            return new TaskPlan(goal, true, steps);
        } catch (Exception e) {
            return null;
        }
    }

    private TaskPlan heuristicPlan(String userPrompt, List<String> availableToolNames) {
        List<TaskPlan.PlanStep> steps = new ArrayList<>();
        int id = 1;
        boolean hasKb = availableToolNames.contains("searchKnowledgeBase");
        boolean hasWeb = availableToolNames.contains("searchWeb");
        boolean wantsPdf = PdfDeliveryRequirement.isRequested(userPrompt);

        if (hasKb) {
            steps.add(new TaskPlan.PlanStep(id++, "检索企业知识库相关规范与资料", "searchKnowledgeBase", TaskPlan.StepStatus.PENDING));
        }
        if (hasWeb && (userPrompt.contains("最新") || userPrompt.contains("联网") || userPrompt.contains("搜索") || !hasKb)) {
            steps.add(new TaskPlan.PlanStep(id++, "联网核实补充外部资料", "searchWeb", TaskPlan.StepStatus.PENDING));
        }
        steps.add(new TaskPlan.PlanStep(id++, "整合多源证据并生成结构化方案", "", TaskPlan.StepStatus.PENDING));
        if (wantsPdf && availableToolNames.contains("generatePDF")) {
            steps.add(new TaskPlan.PlanStep(id++, "生成可下载的 PDF 交付文件", "generatePDF", TaskPlan.StepStatus.PENDING));
        }
        TaskPlan plan = new TaskPlan(userPrompt, true, steps);
        plan.markNextInProgress();
        return plan;
    }
}
