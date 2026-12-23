package com.opsassistant.domain.wallpaper;

public enum AppearanceMode {
    FOCUS("专注模式"),
    PERSONALIZED("个性化模式");

    private final String displayName;

    AppearanceMode(String displayName) {
        this.displayName = displayName;
    }

    public String getDisplayName() {
        return displayName;
    }

    public static AppearanceMode fromStoredValue(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return AppearanceMode.valueOf(raw.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
