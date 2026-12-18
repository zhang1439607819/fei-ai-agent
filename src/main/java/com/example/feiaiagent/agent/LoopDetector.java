package com.example.feiaiagent.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.util.*;

/**
 * Detects repetitive or ping-pong tool call loops using canonicalized JSON argument signatures.
 * Prevents runaway agents from exhausting maxSteps and wasting LLM tokens.
 */
public class LoopDetector {

    private static final ObjectMapper CANONICAL_MAPPER = new ObjectMapper()
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    private final int repeatThreshold;
    private final Map<String, Integer> signatureCounts = new HashMap<>();
    private final List<String> recentSignatures = new ArrayList<>();

    public record CheckResult(boolean loopDetected, String signature, String message) {
        public static CheckResult ok(String signature) {
            return new CheckResult(false, signature, "");
        }
    }

    public LoopDetector(int repeatThreshold) {
        this.repeatThreshold = Math.max(2, repeatThreshold);
    }

    public synchronized CheckResult recordAndCheck(String toolName, String rawArguments) {
        if ("doTerminate".equals(toolName)) {
            return CheckResult.ok("doTerminate");
        }
        String signature = toolName + "::" + canonicalize(rawArguments);
        int count = signatureCounts.merge(signature, 1, Integer::sum);
        recentSignatures.add(signature);

        if (count > repeatThreshold) {
            return new CheckResult(
                    true,
                    signature,
                    "Error: 检测到重复工具调用循环（工具 " + toolName + " 使用相同参数已连续尝试 "
                            + count + " 次）。禁止继续重复调用该参数，请切换工具、调整查询词，或基于已有证据直接收敛总结结果。"
            );
        }

        // Detect A -> B -> A -> B ping-pong cycle
        int n = recentSignatures.size();
        if (n >= 4) {
            String a1 = recentSignatures.get(n - 4);
            String b1 = recentSignatures.get(n - 3);
            String a2 = recentSignatures.get(n - 2);
            String b2 = recentSignatures.get(n - 1);
            if (!a1.equals(b1) && a1.equals(a2) && b1.equals(b2)) {
                return new CheckResult(
                        true,
                        signature,
                        "Error: 检测到交替循环调用（" + toolName + " 与其他工具形成周期性往复）。"
                                + "请立即停止重复试探，整理当前已获得的信息直接向用户交付最终结论。"
                );
            }
        }
        return CheckResult.ok(signature);
    }

    public synchronized int totalRecordedCalls() {
        return recentSignatures.size();
    }

    static String canonicalize(String rawArguments) {
        if (rawArguments == null || rawArguments.isBlank()) return "{}";
        try {
            JsonNode tree = CANONICAL_MAPPER.readTree(rawArguments);
            Object normalized = CANONICAL_MAPPER.treeToValue(tree, Object.class);
            return CANONICAL_MAPPER.writeValueAsString(normalized);
        } catch (Exception e) {
            return rawArguments.replaceAll("\\s+", " ").trim();
        }
    }
}
