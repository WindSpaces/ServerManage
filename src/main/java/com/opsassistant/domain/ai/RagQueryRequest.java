package com.opsassistant.domain.ai;

public record RagQueryRequest(
        String question,
        String appNameFilter,
        String serverTagFilter,
        String versionFilter,
        boolean allowGeneralAdviceFallback,
        boolean includeDrafts,
        boolean includeOutdated
) {
    public RagQueryRequest(String question,
                           String appNameFilter,
                           String serverTagFilter,
                           String versionFilter,
                           boolean allowGeneralAdviceFallback) {
        this(question, appNameFilter, serverTagFilter, versionFilter, allowGeneralAdviceFallback, false, false);
    }
}
