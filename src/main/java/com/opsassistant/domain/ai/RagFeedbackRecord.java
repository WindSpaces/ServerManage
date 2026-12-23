package com.opsassistant.domain.ai;

import java.time.Instant;

/**
 * Local-only answer feedback stored in SQLite (table: rag_feedback). Never uploaded automatically.
 */
public record RagFeedbackRecord(
        String id,
        String question,
        String answerSummary,
        FeedbackType feedbackType,
        String comment,
        String searchMode,
        boolean verifiedKnowledgeUsed,
        Instant createdAt
) {}
