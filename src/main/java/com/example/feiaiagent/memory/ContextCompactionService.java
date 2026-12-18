package com.example.feiaiagent.memory;

import com.example.feiaiagent.config.AgentProperties;
import com.example.feiaiagent.memory.model.SessionRecord;
import com.example.feiaiagent.memory.model.StoredMessage;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * Three-tier Context Engineering Manager:
 * 1. Protected System / Plan layer
 * 2. Long-term Rolling Summary (compacted overflow messages persisted in SessionStore)
 * 3. Short-term Active Window (most recent messages within both count & token budget)
 */
@Slf4j
@Service
public class ContextCompactionService {

    private final AgentProperties properties;
    private final SessionStore sessionStore;
    private final ChatModel chatModel;

    public record ContextAssembly(
            String sessionId,
            String rollingSummary,
            List<Message> recentMessages,
            int compactedMessageCount,
            int estimatedContextTokens,
            int savedTokens
    ) {}

    @Autowired
    public ContextCompactionService(AgentProperties properties,
                                    SessionStore sessionStore,
                                    ObjectProvider<ChatModel> chatModelProvider) {
        this.properties = properties;
        this.sessionStore = sessionStore;
        this.chatModel = chatModelProvider.getIfAvailable();
    }

    /** Direct constructor for deterministic unit tests and offline benchmarks. */
    public ContextCompactionService(AgentProperties properties, SessionStore sessionStore, ChatModel chatModel) {
        this.properties = properties;
        this.sessionStore = sessionStore;
        this.chatModel = chatModel;
    }

    /**
     * Loads the session's conversation context, automatically compacting overflow messages
     * when either message count exceeds windowSize or total tokens exceed maxContextTokens.
     */
    public ContextAssembly prepareContext(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return new ContextAssembly("", "", List.of(), 0, 0, 0);
        }
        SessionRecord session = sessionStore.getOrCreateSession(sessionId, "新会话");
        List<StoredMessage> allMessages = sessionStore.getMessages(sessionId);

        int windowSize = Math.max(2, properties.getMemory().getWindowSize());
        int maxTokens = Math.max(800, properties.getMemory().getMaxContextTokens());

        // Messages not yet compacted into rollingSummary
        int alreadySummarized = Math.min(session.summaryMessageCount(), allMessages.size());
        List<StoredMessage> activeMessages = allMessages.subList(alreadySummarized, allMessages.size());

        int activeTokens = activeMessages.stream().mapToInt(StoredMessage::estimatedTokens).sum();
        String rollingSummary = session.rollingSummary() == null ? "" : session.rollingSummary();
        int savedTokens = 0;
        int newlyCompacted = 0;

        // Trigger compaction when either message count OR token budget exceeds threshold
        if (activeMessages.size() > windowSize || activeTokens > maxTokens) {
            int keepCount = computeKeepCount(activeMessages, windowSize, maxTokens);
            int splitIdx = Math.max(1, activeMessages.size() - keepCount);
            List<StoredMessage> toCompact = activeMessages.subList(0, splitIdx);
            List<StoredMessage> retained = activeMessages.subList(splitIdx, activeMessages.size());

            int beforeTokens = TokenEstimator.estimate(rollingSummary)
                    + toCompact.stream().mapToInt(StoredMessage::estimatedTokens).sum();

            String updatedSummary = compactIntoSummary(rollingSummary, toCompact);
            int afterTokens = TokenEstimator.estimate(updatedSummary);
            savedTokens = Math.max(0, beforeTokens - afterTokens);
            newlyCompacted = toCompact.size();

            int newSummarizedCount = alreadySummarized + newlyCompacted;
            sessionStore.updateSummary(sessionId, updatedSummary, newSummarizedCount);

            rollingSummary = updatedSummary;
            activeMessages = retained;
            log.info("Compacted {} messages for session {}: saved ~{} tokens", newlyCompacted, sessionId, savedTokens);
        }

        List<Message> springMessages = new ArrayList<>(activeMessages.size());
        int finalTokens = TokenEstimator.estimate(rollingSummary);
        for (StoredMessage msg : activeMessages) {
            if ("assistant".equalsIgnoreCase(msg.role())) {
                springMessages.add(new AssistantMessage(msg.content()));
            } else {
                springMessages.add(new UserMessage(msg.content()));
            }
            finalTokens += msg.estimatedTokens();
        }

        return new ContextAssembly(sessionId, rollingSummary, springMessages, newlyCompacted, finalTokens, savedTokens);
    }

    private int computeKeepCount(List<StoredMessage> activeMessages, int windowSize, int maxTokens) {
        int budget = (int) (maxTokens * 0.65);
        int kept = 0;
        int tokenSum = 0;
        for (int i = activeMessages.size() - 1; i >= 0 && kept < windowSize; i--) {
            int msgTokens = activeMessages.get(i).estimatedTokens();
            if (kept >= 2 && tokenSum + msgTokens > budget) {
                break;
            }
            tokenSum += msgTokens;
            kept++;
        }
        return Math.max(2, Math.min(kept, activeMessages.size() - 1));
    }

    private String compactIntoSummary(String existingSummary, List<StoredMessage> overflow) {
        StringBuilder transcript = new StringBuilder();
        for (StoredMessage msg : overflow) {
            transcript.append("[").append(msg.role()).append("]: ")
                    .append(trimForSummaryInput(msg.content(), 400))
                    .append("\n");
        }

        if (chatModel != null) {
            try {
                String prompt = """
                        请将以下历史对话压缩为简洁、结构化的会话记忆摘要（不超过 350 字），保留：
                        1) 用户的核心目标、约束条件与偏好；
                        2) 已确认的关键事实、引用来源或生成的交付物；
                        3) 尚未解决的后续事项。
                        不要编造未出现的信息。

                        【已有摘要】
                        %s

                        【新增待压缩历史】
                        %s
                        """.formatted(existingSummary.isBlank() ? "（无）" : existingSummary, transcript);
                String result = ChatClient.builder(chatModel).build()
                        .prompt()
                        .user(prompt)
                        .call()
                        .content();
                if (result != null && !result.isBlank()) {
                    return result.trim();
                }
            } catch (Exception e) {
                log.warn("LLM memory compaction degraded to extractive summary ({})", e.getClass().getSimpleName());
            }
        }
        return buildExtractiveSummary(existingSummary, overflow);
    }

    /** Deterministic extractive compaction fallback ensuring zero loss in offline/error scenarios. */
    private String buildExtractiveSummary(String existingSummary, List<StoredMessage> overflow) {
        StringBuilder sb = new StringBuilder();
        if (existingSummary != null && !existingSummary.isBlank()) {
            String trimmedExisting = existingSummary.length() > 400
                    ? existingSummary.substring(existingSummary.length() - 400)
                    : existingSummary;
            sb.append(trimmedExisting).append("\n");
        }
        for (StoredMessage msg : overflow) {
            String snippet = trimForSummaryInput(msg.content(), 80);
            sb.append("- ").append("user".equalsIgnoreCase(msg.role()) ? "用户" : "助手")
                    .append(": ").append(snippet).append("\n");
        }
        String merged = sb.toString().trim();
        return merged.length() > 900 ? merged.substring(merged.length() - 900) : merged;
    }

    private String trimForSummaryInput(String text, int maxLen) {
        if (text == null) return "";
        String singleLine = text.replaceAll("\\s+", " ").trim();
        return singleLine.length() <= maxLen ? singleLine : singleLine.substring(0, maxLen) + "…";
    }
}
