package com.opsassistant.domain.ai;

import java.time.Instant;

/**
 * Local-only record of unanswered (NO_KNOWLEDGE) questions to help users identify missing manuals.
 */
public record RagMissedQueryRecord(
        String id,
        String question,
        String appFilter,
        String serverFilter,
        String versionFilter,
        int hitCount,
        Instant lastAskedAt,
        String resolvedEntryId
) {}
