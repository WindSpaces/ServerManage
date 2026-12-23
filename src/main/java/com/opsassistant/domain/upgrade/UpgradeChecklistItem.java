package com.opsassistant.domain.upgrade;

/**
 * Single manual checklist item inside an UpgradeTask.
 * Checking an item is purely a human record — it NEVER executes server commands or verifies server state automatically.
 */
public record UpgradeChecklistItem(
        String id,
        Category category,
        String title,
        String command,
        boolean checked,
        String actualResult
) {
    public enum Category {
        PRE_CHECK("升级前检查"),
        STEP("人工执行步骤"),
        VERIFY("升级后验证");

        private final String displayName;

        Category(String displayName) {
            this.displayName = displayName;
        }

        public String getDisplayName() {
            return displayName;
        }
    }

    public UpgradeChecklistItem {
        category = category == null ? Category.STEP : category;
        title = title == null ? "" : title;
        command = command == null ? "" : command;
        actualResult = actualResult == null ? "" : actualResult;
    }

    public UpgradeChecklistItem withCheckedAndResult(boolean newChecked, String newResult) {
        return new UpgradeChecklistItem(id, category, title, command, newChecked, newResult == null ? "" : newResult);
    }
}
