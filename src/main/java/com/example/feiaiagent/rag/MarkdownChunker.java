package com.example.feiaiagent.rag;

import com.example.feiaiagent.rag.model.KnowledgeChunk;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Heading-aware Markdown chunker with sliding character overlap and SHA-256 hashing.
 * Preserves hierarchical heading breadcrumbs so retrieved fragments stay interpretable.
 */
@Component
public class MarkdownChunker {

    private static final Pattern HEADING_PATTERN = Pattern.compile("^(#{1,4})\\s+(.+?)\\s*$");

    public List<KnowledgeChunk> chunk(String docId, String docTitle, String category, String rawMarkdown,
                                      int chunkSize, int chunkOverlap) {
        if (rawMarkdown == null || rawMarkdown.isBlank()) {
            return List.of();
        }
        int effectiveSize = Math.max(120, chunkSize);
        int effectiveOverlap = Math.max(0, Math.min(chunkOverlap, effectiveSize / 2));

        List<Section> sections = parseSections(rawMarkdown, docTitle);
        List<KnowledgeChunk> chunks = new ArrayList<>();
        int index = 0;

        for (Section section : sections) {
            String body = section.body.trim();
            if (body.isEmpty()) continue;

            if (body.length() <= effectiveSize) {
                chunks.add(buildChunk(docId, docTitle, category, index++, section.breadcrumb, body));
            } else {
                for (String piece : splitWithOverlap(body, effectiveSize, effectiveOverlap)) {
                    if (!piece.isBlank()) {
                        chunks.add(buildChunk(docId, docTitle, category, index++, section.breadcrumb, piece));
                    }
                }
            }
        }
        return chunks;
    }

    public String sha256(String content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(content.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private KnowledgeChunk buildChunk(String docId, String docTitle, String category,
                                      int index, String sectionTitle, String body) {
        String chunkId = docId + "#c" + index;
        return new KnowledgeChunk(chunkId, docId, docTitle, category, index, sectionTitle, body);
    }

    private List<Section> parseSections(String markdown, String fallbackTitle) {
        String normalized = markdown.replace("\r\n", "\n");
        String[] lines = normalized.split("\n");
        Deque<Heading> stack = new ArrayDeque<>();
        List<Section> sections = new ArrayList<>();
        StringBuilder currentBody = new StringBuilder();
        String currentBreadcrumb = fallbackTitle;
        boolean inCodeFence = false;

        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.startsWith("```")) {
                inCodeFence = !inCodeFence;
                currentBody.append(line).append('\n');
                continue;
            }
            if (!inCodeFence) {
                Matcher matcher = HEADING_PATTERN.matcher(trimmed);
                if (matcher.matches()) {
                    if (!currentBody.isEmpty()) {
                        sections.add(new Section(currentBreadcrumb, currentBody.toString()));
                        currentBody.setLength(0);
                    }
                    int level = matcher.group(1).length();
                    String title = matcher.group(2).trim();
                    while (!stack.isEmpty() && stack.peek().level >= level) {
                        stack.pop();
                    }
                    stack.push(new Heading(level, title));
                    currentBreadcrumb = formatBreadcrumb(stack);
                    continue;
                }
            }
            currentBody.append(line).append('\n');
        }
        if (!currentBody.isEmpty()) {
            sections.add(new Section(currentBreadcrumb, currentBody.toString()));
        }
        return sections;
    }

    private String formatBreadcrumb(Deque<Heading> stack) {
        List<String> titles = new ArrayList<>();
        Iterator<Heading> it = stack.descendingIterator();
        while (it.hasNext()) {
            titles.add(it.next().title);
        }
        return String.join(" > ", titles);
    }

    private List<String> splitWithOverlap(String text, int maxChars, int overlap) {
        String[] paragraphs = text.split("\n{2,}");
        List<String> result = new ArrayList<>();
        StringBuilder current = new StringBuilder();

        for (String rawPara : paragraphs) {
            String para = rawPara.trim();
            if (para.isEmpty()) continue;

            if (para.length() > maxChars) {
                if (!current.isEmpty()) {
                    result.add(current.toString().trim());
                    current.setLength(0);
                }
                int start = 0;
                while (start < para.length()) {
                    int end = Math.min(para.length(), start + maxChars);
                    result.add(para.substring(start, end).trim());
                    if (end >= para.length()) break;
                    start = Math.max(start + 1, end - overlap);
                }
                continue;
            }

            if (current.length() + para.length() + 2 > maxChars && !current.isEmpty()) {
                String completed = current.toString().trim();
                result.add(completed);
                current.setLength(0);
                if (overlap > 0 && completed.length() > overlap) {
                    current.append(completed.substring(completed.length() - overlap)).append("\n\n");
                }
            }
            if (!current.isEmpty()) {
                current.append("\n\n");
            }
            current.append(para);
        }

        if (!current.isEmpty()) {
            result.add(current.toString().trim());
        }
        return result;
    }

    private record Heading(int level, String title) {}
    private record Section(String breadcrumb, String body) {}
}
