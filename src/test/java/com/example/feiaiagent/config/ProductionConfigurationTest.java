package com.example.feiaiagent.config;

import com.example.feiaiagent.tools.ToolRegistration;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.io.FileSystemResource;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;
import static org.junit.jupiter.api.Assertions.*;

class ProductionConfigurationTest {
    @Test
    void productionRetainsDeliveryToolsButDisablesTerminalAndGeneralFileAccess() throws Exception {
        try (var context = new AnnotationConfigApplicationContext()) {
            var loader = new YamlPropertySourceLoader();
            for (var source : loader.load("prod", new FileSystemResource("src/main/resources/application-prod.yml"))) {
                context.getEnvironment().getPropertySources().addLast(source);
            }
            context.getEnvironment().getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource(
                    "test-secrets", java.util.Map.of("SEARCH_API_KEY", "")));
            context.register(ToolRegistration.class);
            context.refresh();
            var tools = context.getBean("allTools", ToolCallback[].class);
            Set<String> names = Arrays.stream(tools).map(t -> t.getToolDefinition().name()).collect(Collectors.toSet());
            assertEquals(Set.of("searchWeb", "scrapeWebPage", "downloadResource", "doTerminate", "generatePDF"), names);
            // Missing search credentials fail locally, without requesting the upstream service.
            assertTrue(Arrays.stream(tools).filter(t -> t.getToolDefinition().name().equals("searchWeb")).findFirst()
                    .orElseThrow().call("{\"query\":\"test\"}").contains("SEARCH_API_KEY 未配置"));
        }
    }
}
