package com.opsassistant.domain.ai;

public enum CitationValidationStatus {
    VALID("引用校验通过"),
    INCOMPLETE_CITATIONS("引用不完整（非已验证依据）"),
    NO_CITATIONS("正文未提供知识库引用"),
    INVALID_REFERENCE("存在非法引用编号"),
    UNCHECKED("未校验（非知识库回答）");

    private final String displayName;

    CitationValidationStatus(String displayName) {
        this.displayName = displayName;
    }

    public String getDisplayName() {
        return displayName;
    }
}
