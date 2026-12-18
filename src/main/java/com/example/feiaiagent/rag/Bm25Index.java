package com.example.feiaiagent.rag;

import com.example.feiaiagent.rag.model.KnowledgeChunk;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Thread-safe Okapi BM25 inverted index supporting both technical English identifiers
 * (snake_case, camelCase, dotted names) and Chinese bigrams/unigrams.
 */
@Component
public class Bm25Index {

    private static final double K1 = 1.5;
    private static final double B = 0.75;
    private static final Pattern TOKEN_PATTERN = Pattern.compile("[a-zA-Z0-9_.-]+|[\\u4e00-\\u9fff]+");

    private final ReadWriteLock lock = new ReentrantReadWriteLock();
    private final Map<String, KnowledgeChunk> chunks = new LinkedHashMap<>();
    private final Map<String, Map<String, Integer>> docTermFreqs = new HashMap<>();
    private final Map<String, Integer> docLengths = new HashMap<>();
    private final Map<String, Set<String>> invertedIndex = new HashMap<>();
    private long totalTokenLength = 0L;

    public record ScoredChunk(KnowledgeChunk chunk, double score) {}

    public void addChunks(Collection<KnowledgeChunk> newChunks) {
        if (newChunks == null || newChunks.isEmpty()) return;
        lock.writeLock().lock();
        try {
            for (KnowledgeChunk chunk : newChunks) {
                removeChunkInternal(chunk.chunkId());
                String searchable = chunk.docTitle() + " " + chunk.sectionTitle() + " " + chunk.content();
                List<String> tokens = tokenize(searchable);
                Map<String, Integer> tf = new HashMap<>();
                for (String token : tokens) {
                    tf.merge(token, 1, Integer::sum);
                }
                chunks.put(chunk.chunkId(), chunk);
                docTermFreqs.put(chunk.chunkId(), tf);
                docLengths.put(chunk.chunkId(), tokens.size());
                totalTokenLength += tokens.size();
                for (String term : tf.keySet()) {
                    invertedIndex.computeIfAbsent(term, k -> new HashSet<>()).add(chunk.chunkId());
                }
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    public void removeByDocId(String docId) {
        lock.writeLock().lock();
        try {
            List<String> toRemove = chunks.values().stream()
                    .filter(c -> Objects.equals(c.docId(), docId))
                    .map(KnowledgeChunk::chunkId)
                    .toList();
            for (String chunkId : toRemove) {
                removeChunkInternal(chunkId);
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    public void clear() {
        lock.writeLock().lock();
        try {
            chunks.clear();
            docTermFreqs.clear();
            docLengths.clear();
            invertedIndex.clear();
            totalTokenLength = 0L;
        } finally {
            lock.writeLock().unlock();
        }
    }

    public List<ScoredChunk> search(String query, String category, int topK) {
        if (query == null || query.isBlank() || topK <= 0) return List.of();
        List<String> queryTokens = tokenize(query);
        if (queryTokens.isEmpty()) return List.of();

        lock.readLock().lock();
        try {
            int docCount = chunks.size();
            if (docCount == 0) return List.of();
            double avgDocLen = Math.max(1.0, (double) totalTokenLength / docCount);

            Map<String, Double> scores = new HashMap<>();
            Set<String> uniqueQueryTerms = new LinkedHashSet<>(queryTokens);

            for (String term : uniqueQueryTerms) {
                Set<String> postings = invertedIndex.get(term);
                if (postings == null || postings.isEmpty()) continue;

                int df = postings.size();
                double idf = Math.log(1.0 + (docCount - df + 0.5) / (df + 0.5));
                for (String chunkId : postings) {
                    KnowledgeChunk chunk = chunks.get(chunkId);
                    if (chunk == null) continue;
                    if (category != null && !category.isBlank() && !"all".equalsIgnoreCase(category)
                            && !category.equalsIgnoreCase(chunk.category())) {
                        continue;
                    }
                    int tf = docTermFreqs.get(chunkId).getOrDefault(term, 0);
                    int dl = docLengths.getOrDefault(chunkId, 1);
                    double numerator = tf * (K1 + 1.0);
                    double denominator = tf + K1 * (1.0 - B + B * (dl / avgDocLen));
                    scores.merge(chunkId, idf * (numerator / denominator), Double::sum);
                }
            }

            return scores.entrySet().stream()
                    .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
                    .limit(topK)
                    .map(e -> new ScoredChunk(chunks.get(e.getKey()), e.getValue()))
                    .toList();
        } finally {
            lock.readLock().unlock();
        }
    }

    public int size() {
        lock.readLock().lock();
        try {
            return chunks.size();
        } finally {
            lock.readLock().unlock();
        }
    }

    public Optional<KnowledgeChunk> findChunk(String chunkId) {
        lock.readLock().lock();
        try {
            return Optional.ofNullable(chunks.get(chunkId));
        } finally {
            lock.readLock().unlock();
        }
    }

    private void removeChunkInternal(String chunkId) {
        KnowledgeChunk removed = chunks.remove(chunkId);
        if (removed == null) return;
        Integer len = docLengths.remove(chunkId);
        if (len != null) totalTokenLength = Math.max(0, totalTokenLength - len);
        Map<String, Integer> tf = docTermFreqs.remove(chunkId);
        if (tf != null) {
            for (String term : tf.keySet()) {
                Set<String> postings = invertedIndex.get(term);
                if (postings != null) {
                    postings.remove(chunkId);
                    if (postings.isEmpty()) invertedIndex.remove(term);
                }
            }
        }
    }

    /**
     * Bilingual tokenizer:
     * - English/identifier tokens: lowercase full token + sub-parts split by _, -, . or camelCase
     * - Chinese text: sliding bigrams (primary signal) + unigrams (recall safety net)
     */
    public static List<String> tokenize(String text) {
        if (text == null || text.isBlank()) return List.of();
        List<String> tokens = new ArrayList<>();
        Matcher matcher = TOKEN_PATTERN.matcher(text);
        while (matcher.find()) {
            String segment = matcher.group();
            if (isChinese(segment.charAt(0))) {
                for (int i = 0; i < segment.length(); i++) {
                    tokens.add(String.valueOf(segment.charAt(i)));
                    if (i + 1 < segment.length()) {
                        tokens.add(segment.substring(i, i + 2));
                    }
                }
            } else {
                String lower = segment.toLowerCase(Locale.ROOT);
                tokens.add(lower);
                // Also split snake_case / kebab-case / dotted / camelCase identifiers
                String[] parts = segment.replaceAll("([a-z])([A-Z])", "$1 $2").split("[_.\\-\\s]+");
                if (parts.length > 1) {
                    for (String part : parts) {
                        if (part.length() >= 2) {
                            tokens.add(part.toLowerCase(Locale.ROOT));
                        }
                    }
                }
            }
        }
        return tokens;
    }

    private static boolean isChinese(char c) {
        return c >= '\u4e00' && c <= '\u9fff';
    }
}
