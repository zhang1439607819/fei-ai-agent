package com.example.feiaiagent.rag;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.preretrieval.query.transformation.QueryTransformer;
import org.springframework.ai.rag.preretrieval.query.transformation.RewriteQueryTransformer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Rewrites conversational user queries into dense retrieval-friendly search queries.
 * Falls back cleanly to the original query when the LLM is unavailable.
 */
@Slf4j
@Component
public class QueryRewriter {

    private final QueryTransformer queryTransformer;

    public QueryRewriter(ObjectProvider<ChatModel> chatModelProvider) {
        ChatModel chatModel = chatModelProvider.getIfAvailable();
        if (chatModel != null) {
            ChatClient.Builder builder = ChatClient.builder(chatModel);
            this.queryTransformer = RewriteQueryTransformer.builder()
                    .chatClientBuilder(builder)
                    .build();
        } else {
            this.queryTransformer = null;
        }
    }

    public String doQueryRewrite(String prompt) {
        if (prompt == null || prompt.isBlank() || queryTransformer == null) {
            return prompt;
        }
        try {
            Query transformed = queryTransformer.apply(new Query(prompt));
            return (transformed != null && transformed.text() != null && !transformed.text().isBlank())
                    ? transformed.text()
                    : prompt;
        } catch (Exception e) {
            log.warn("Query rewrite degraded to original query ({})", e.getClass().getSimpleName());
            return prompt;
        }
    }
}
