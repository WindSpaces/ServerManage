package com.opsassistant.domain.ai;

public enum FeedbackType {
    ACCURATE("准确"),
    MISSING_PREREQUISITE("缺少前置条件"),
    CITATION_ERROR("引用错误"),
    OUTDATED_CONTENT("内容已过时"),
    OTHER("其他反馈");

    private final String displayName;

    FeedbackType(String displayName) {
        this.displayName = displayName;
    }

    public String getDisplayName() {
        return displayName;
    }
}
