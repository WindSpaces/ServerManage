package com.opsassistant.domain.knowledge;

import java.time.Instant;
import java.util.List;

/**
 * Immutable historical snapshot of a KnowledgeEntry revision stored in knowledge_revision.
 */
public record KnowledgeRevision(
        String id,
        String entryId,
        int versionNumber,
        String title,
        String appName,
        List<String> serverTags,
        String applicableVersion,
        KnowledgeStatus status,
        String contentMarkdown,
        String notes,
        String changeSummary,
        String contentSha256,
        Instant createdAt
) {
    public KnowledgeRevision {
        serverTags = serverTags == null ? List.of() : List.copyOf(serverTags);
        status = status == null ? KnowledgeStatus.DRAFT : status;
        applicableVersion = applicableVersion == null ? "" : applicableVersion;
        contentMarkdown = contentMarkdown == null ? "" : contentMarkdown;
        notes = notes == null ? "" : notes;
        changeSummary = changeSummary == null ? "" : changeSummary;
        contentSha256 = contentSha256 == null ? "" : contentSha256;
    }
}
