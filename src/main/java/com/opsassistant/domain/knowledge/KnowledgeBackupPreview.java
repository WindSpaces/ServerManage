package com.opsassistant.domain.knowledge;

import java.time.Instant;
import java.util.List;

public record KnowledgeBackupPreview(
        String formatVersion,
        int schemaVersion,
        Instant createdAt,
        int backupEntryCount,
        int backupRevisionCount,
        int backupSettingCount,
        int currentLocalEntryCount,
        int currentLocalRevisionCount,
        List<String> overlappingEntryTitles,
        boolean excludesCredentials
) {
    public KnowledgeBackupPreview {
        overlappingEntryTitles = overlappingEntryTitles == null ? List.of() : List.copyOf(overlappingEntryTitles);
    }
}
