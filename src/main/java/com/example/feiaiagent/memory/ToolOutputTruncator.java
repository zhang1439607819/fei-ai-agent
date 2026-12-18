package com.example.feiaiagent.memory;

import com.example.feiaiagent.constant.FileConstant;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Prevents oversized tool payloads (e.g. scraped web pages or long search dumps)
 * from overflowing the LLM context window. Archives the full raw payload to disk
 * and injects a head + tail excerpt with exact token savings metrics.
 */
@Slf4j
public class ToolOutputTruncator {

    private final int maxChars;
    private final Path archiveRoot;
    private final AtomicInteger counter = new AtomicInteger(1);

    public record TruncationResult(
            String content,
            boolean truncated,
            int originalChars,
            int finalChars,
            int savedTokens,
            String archivePath
    ) {}

    public ToolOutputTruncator(int maxChars) {
        this(maxChars, Path.of(FileConstant.FILE_SAVE_DIR, "tool-archive"));
    }

    public ToolOutputTruncator(int maxChars, Path archiveRoot) {
        this.maxChars = Math.max(400, maxChars);
        this.archiveRoot = archiveRoot;
    }

    public TruncationResult truncateIfNeeded(String runId, String toolName, String rawOutput) {
        if (rawOutput == null || rawOutput.length() <= maxChars) {
            int len = rawOutput == null ? 0 : rawOutput.length();
            return new TruncationResult(rawOutput == null ? "" : rawOutput, false, len, len, 0, null);
        }

        // Preserve 70% from head (usually titles, primary matches, download URLs) and 30% from tail (conclusions/errors)
        int headChars = (int) (maxChars * 0.7);
        int tailChars = Math.max(120, maxChars - headChars - 160);
        String archivedPath = archiveRaw(runId, toolName, rawOutput);

        String head = rawOutput.substring(0, Math.min(headChars, rawOutput.length()));
        String tail = rawOutput.substring(Math.max(head.length(), rawOutput.length() - tailChars));
        int omitted = rawOutput.length() - head.length() - tail.length();

        StringBuilder compact = new StringBuilder();
        compact.append(head)
                .append("\n\n...[工具输出已裁剪，省略中间 ")
                .append(omitted)
                .append(" 字符以控制上下文预算");
        if (archivedPath != null) {
            compact.append("；完整原文已归档: ").append(archivedPath);
        }
        compact.append("]...\n\n")
                .append(tail);

        String resultText = compact.toString();
        int originalTokens = TokenEstimator.estimate(rawOutput);
        int finalTokens = TokenEstimator.estimate(resultText);
        int saved = Math.max(0, originalTokens - finalTokens);

        return new TruncationResult(resultText, true, rawOutput.length(), resultText.length(), saved, archivedPath);
    }

    private String archiveRaw(String runId, String toolName, String rawOutput) {
        try {
            String safeRun = (runId == null || runId.isBlank()) ? "adhoc" : runId.replaceAll("[^a-zA-Z0-9_-]", "");
            String safeTool = (toolName == null || toolName.isBlank()) ? "tool" : toolName.replaceAll("[^a-zA-Z0-9_-]", "");
            Path runDir = archiveRoot.resolve(safeRun);
            Files.createDirectories(runDir);
            Path target = runDir.resolve(safeTool + "-" + counter.getAndIncrement() + ".txt");
            Files.writeString(target, rawOutput, StandardCharsets.UTF_8);
            return target.toAbsolutePath().toString();
        } catch (IOException e) {
            log.debug("Failed to archive truncated tool output: {}", e.getMessage());
            return null;
        }
    }
}
