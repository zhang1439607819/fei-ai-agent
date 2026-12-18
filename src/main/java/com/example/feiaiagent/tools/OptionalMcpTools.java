package com.example.feiaiagent.tools;

import io.modelcontextprotocol.client.McpSyncClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.mcp.SyncMcpToolCallbackProvider;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Primary;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import jakarta.annotation.PreDestroy;
import java.util.*;
import java.util.concurrent.*;

/** Local tools are immediately usable; independent MCP discovery never blocks a request. */
@Component
@Primary
public class OptionalMcpTools implements ToolCallbackProvider {
    private static final Logger log = LoggerFactory.getLogger(OptionalMcpTools.class);
    private final ToolCallback[] localTools;
    private final ObjectProvider<List<McpSyncClient>> clients;
    private final Map<McpSyncClient, ToolCallback[]> connected = new ConcurrentHashMap<>();
    private final ScheduledExecutorService discovery = Executors.newScheduledThreadPool(2, runnable -> {
        Thread thread = new Thread(runnable, "optional-mcp-discovery");
        thread.setDaemon(true);
        return thread;
    });

    public OptionalMcpTools(@Qualifier("allTools") ToolCallback[] localTools,
                            ObjectProvider<List<McpSyncClient>> clients) {
        this.localTools = localTools;
        this.clients = clients;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void discover() {
        discovery.execute(() -> {
            try {
                List<McpSyncClient> available = clients.getIfAvailable(Collections::emptyList);
                for (McpSyncClient client : available) {
                    // One absent server must not stop discovery of other servers; retry in the background.
                    discovery.scheduleWithFixedDelay(() -> connect(client), 0, 60, TimeUnit.SECONDS);
                }
            } catch (RuntimeException e) {
                log.warn("MCP clients unavailable ({}); local tools remain enabled", e.getClass().getSimpleName());
            }
        });
    }

    void connect(McpSyncClient client) {
        if (connected.containsKey(client)) return;
        try {
            if (!client.isInitialized()) client.initialize();
            ToolCallback[] tools = new SyncMcpToolCallbackProvider(client).getToolCallbacks();
            connected.put(client, tools);
            log.info("Optional MCP connected: {} tools", tools.length);
        } catch (RuntimeException e) {
            log.warn("Optional MCP unavailable ({}); continuing with local tools", e.getClass().getSimpleName());
        }
    }

    /** Fresh wrappers for each request: failures in one conversation never disable another. */
    @Override
    public ToolCallback[] getToolCallbacks() {
        return merge(localTools, connected.values());
    }

    static ToolCallback[] merge(ToolCallback[] localTools, Collection<ToolCallback[]> remoteTools) {
        Map<String, ToolCallback> tools = new LinkedHashMap<>();
        for (ToolCallback tool : localTools) tools.put(tool.getToolDefinition().name(), tool);
        for (ToolCallback[] remote : remoteTools) {
            for (ToolCallback tool : remote) tools.putIfAbsent(tool.getToolDefinition().name(), tool);
        }
        return tools.values().stream().map(ResilientToolCallback::new).toArray(ToolCallback[]::new);
    }
    @PreDestroy public void close() { discovery.shutdownNow(); }
}
