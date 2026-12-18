package com.example.feiaiagent.tools;

import org.springframework.ai.tool.annotation.Tool;

/**
 * 终止工具类（作用是让自主规划智能体能够合理地中断）
 */
public class TerminateTool {
    @Tool(description = "Terminate only after delivering the requested result or a clearly labeled reference version. If PDF was requested, attempt generatePDF first; if it fails, deliver the full text in chat before terminating. Missing MCP/search alone is not a reason to skip delivery.")
    public String doTerminate() {
        return "任务结束";
    }
}
