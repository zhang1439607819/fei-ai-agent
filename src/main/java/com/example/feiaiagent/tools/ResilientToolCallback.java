package com.example.feiaiagent.tools;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;

/** Per conversation: failing dependencies must not prevent using the remaining tools. */
public final class ResilientToolCallback implements ToolCallback {
    private final ToolCallback delegate;
    private int consecutiveFailures;

    public ResilientToolCallback(ToolCallback delegate) { this.delegate = delegate; }
    @Override public ToolDefinition getToolDefinition() { return delegate.getToolDefinition(); }
    @Override public ToolMetadata getToolMetadata() { return delegate.getToolMetadata(); }
    @Override public String call(String input) { return execute(input, null); }
    @Override public String call(String input, ToolContext context) { return execute(input, context); }

    private synchronized String execute(String input, ToolContext context) {
        if (consecutiveFailures >= 2) return unavailable();
        try {
            String result = context == null ? delegate.call(input) : delegate.call(input, context);
            if (isFailure(result)) {
                consecutiveFailures++;
                return result + "\n" + fallbackInstruction();
            }
            consecutiveFailures = 0;
            return result;
        } catch (RuntimeException e) {
            consecutiveFailures++;
            // Do not expose transport URLs, credentials or raw exception messages to the model.
            return "Error: 工具 " + getToolDefinition().name() + " 调用失败（"
                    + e.getClass().getSimpleName() + "）。" + fallbackInstruction();
        }
    }
    public static boolean isFailure(String value) {
        if (value == null || value.isBlank()) return true;
        String text = value.stripLeading();
        return text.startsWith("Error") || text.startsWith("\"Error")
                || text.startsWith("错误") || text.matches("(?s).*\"isError\"\\s*:\\s*true.*");
    }
    private String unavailable() {
        return "Error: 工具 " + getToolDefinition().name() + " 连续失败，当前对话已暂停调用。" + fallbackInstruction();
    }
    private String fallbackInstruction() {
        return "请使用其他可用工具；若仍无法核实，基于用户信息提供明确标注‘未核实’的参考方案。"
                + "用户要求 PDF 时仍应调用 generatePDF 生成参考版，不得编造来源、地址或距离。"
                + "若 PDF 工具本身失败则直接在聊天交付正文。";
    }
}
