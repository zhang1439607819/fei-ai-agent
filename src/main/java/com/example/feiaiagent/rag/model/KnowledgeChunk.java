package com.example.feiaiagent.rag.model;

/**
 * Structure-aware document chunk retaining its document & Markdown heading breadcrumb.
 */
public record KnowledgeChunk(
        String chunkId,
        String docId,
        String docTitle,
        String category,
        int chunkIndex,
        String sectionTitle,
        String content
) {
    public String citationLabel() {
        if (sectionTitle == null || sectionTitle.isBlank()) {
            return docTitle;
        }
        return docTitle + " > " + sectionTitle;
    }
}
