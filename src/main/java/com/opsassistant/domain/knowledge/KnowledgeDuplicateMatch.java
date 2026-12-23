package com.opsassistant.domain.knowledge;

public record KnowledgeDuplicateMatch(
        KnowledgeEntry existingEntry,
        MatchType matchType,
        double similarityScore,
        String reason
) {
    public enum MatchType {
        EXACT_TITLE("标题完全相同"),
        SAME_APP_AND_VERSION("应用名与适用版本相同"),
        IDENTICAL_CONTENT_HASH("正文内容摘要完全一致"),
        SIMILAR_CONTENT("正文内容高度相似");

        private final String displayName;

        MatchType(String displayName) {
            this.displayName = displayName;
        }

        public String getDisplayName() {
            return displayName;
        }
    }

    public enum DuplicateImportAction {
        REPLACE_EXISTING_AS_DRAFT,
        CREATE_NEW_VERSION,
        SKIP_CANCEL
    }
}
