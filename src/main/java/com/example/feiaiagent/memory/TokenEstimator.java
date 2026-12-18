package com.example.feiaiagent.memory;

/**
 * Lightweight bilingual (CJK + English/code) token estimator for context budgeting
 * and compaction savings metrics without heavy native tokenizer dependencies.
 */
public final class TokenEstimator {

    private TokenEstimator() {}

    public static int estimate(String text) {
        if (text == null || text.isEmpty()) return 0;
        int cjkChars = 0;
        int otherChars = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= '\u4e00' && c <= '\u9fff') {
                cjkChars++;
            } else {
                otherChars++;
            }
        }
        // Empirical ratios for Qwen / GPT-4o tokenizers: ~1.5 CJK chars/token, ~4 ASCII chars/token
        return (int) Math.ceil(cjkChars / 1.5 + otherChars / 4.0);
    }
}
