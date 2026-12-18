package com.example.feiaiagent.tools;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import java.util.Arrays;
import java.util.function.BooleanSupplier;

/** Prevent a missing external dependency from causing termination before attempting a requested PDF. */
public final class DeliveryToolCallbacks {
    private DeliveryToolCallbacks() {}
    public static ToolCallback[] wrap(ToolCallback[] tools, BooleanSupplier pdfRequested) {
        boolean[] attempted = {false};
        return Arrays.stream(tools).map(delegate -> new ToolCallback() {
            public ToolDefinition getToolDefinition() { return delegate.getToolDefinition(); }
            public ToolMetadata getToolMetadata() { return delegate.getToolMetadata(); }
            public String call(String input) { return call(input, null); }
            public String call(String input, ToolContext context) {
                String name = getToolDefinition().name();
                if (name.equals("generatePDF")) attempted[0] = true;
                if (name.equals("doTerminate") && pdfRequested.getAsBoolean() && !attempted[0]) {
                    return "Error: 用户要求 PDF，但尚未尝试生成。请先整理已核实内容或明确标注未核实的参考方案，"
                            + "调用 generatePDF。缺少网络或 MCP 不是跳过交付的理由。";
                }
                return context == null ? delegate.call(input) : delegate.call(input, context);
            }
        }).toArray(ToolCallback[]::new);
    }
}
