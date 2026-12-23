package com.opsassistant.domain.ai;

import java.util.List;

public record RagQueryRequest(
        String question,
        String appNameFilter,
        String serverTagFilter,
        String versionFilter,
        boolean allowGeneralAdviceFallback,
        boolean includeDrafts,
        boolean includeOutdated,
        List<ConversationTurn> conversationHistory
) {
    public RagQueryRequest {
        conversationHistory = conversationHistory == null ? List.of() : List.copyOf(conversationHistory);
    }

    public RagQueryRequest(String question,
                           String appNameFilter,
                           String serverTagFilter,
                           String versionFilter,
                           boolean allowGeneralAdviceFallback) {
        this(question, appNameFilter, serverTagFilter, versionFilter, allowGeneralAdviceFallback, false, false, List.of());
    }

    public RagQueryRequest(String question,
                           String appNameFilter,
                           String serverTagFilter,
                           String versionFilter,
                           boolean allowGeneralAdviceFallback,
                           boolean includeDrafts,
                           boolean includeOutdated) {
        this(question, appNameFilter, serverTagFilter, versionFilter, allowGeneralAdviceFallback, includeDrafts, includeOutdated, List.of());
    }
}
