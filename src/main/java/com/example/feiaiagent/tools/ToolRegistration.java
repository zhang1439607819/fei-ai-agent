package com.example.feiaiagent.tools;

import com.example.feiaiagent.rag.KnowledgeBaseService;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.List;

/**
 * Centralized registration for built-in Agent tools (Agentic RAG + Web + Delivery).
 */
@Configuration
public class ToolRegistration {

    @Value("${search-api.api-key:}")
    private String searchApiKey;

    @Value("${agent.tools.terminal-enabled:false}")
    private boolean terminalEnabled;

    @Value("${agent.tools.file-operation-enabled:false}")
    private boolean fileOperationEnabled;

    @Bean
    public ToolCallback[] allTools(ObjectProvider<KnowledgeBaseService> knowledgeBaseServiceProvider) {
        WebSearchTool webSearchTool = new WebSearchTool(searchApiKey);
        WebScrapingTool webScrapingTool = new WebScrapingTool();
        ResourceDownloadTool resourceDownloadTool = new ResourceDownloadTool();
        PDFGenerationTool pdfGenerationTool = new PDFGenerationTool();
        TerminateTool terminateTool = new TerminateTool();

        List<Object> tools = new ArrayList<>(List.of(
                webSearchTool, webScrapingTool, resourceDownloadTool, terminateTool, pdfGenerationTool
        ));

        KnowledgeBaseService knowledgeBaseService = knowledgeBaseServiceProvider.getIfAvailable();
        if (knowledgeBaseService != null) {
            tools.add(new KnowledgeSearchTool(knowledgeBaseService));
        }
        if (fileOperationEnabled) {
            tools.add(new FileOperationTool());
        }
        if (terminalEnabled) {
            tools.add(new TerminalOperationTool());
        }
        return ToolCallbacks.from(tools.toArray());
    }
}
