package com.opsassistant.domain.server;

public enum ConnectionState {
    DISCONNECTED("未连接"),
    CONNECTING("连接中..."),
    CONNECTED("已连接"),
    UNSTABLE("连接不稳定"),
    AUTH_FAILED("认证失败"),
    HOST_KEY_MISMATCH("主机指纹异常"),
    ERROR("连接异常");

    private final String displayName;

    ConnectionState(String displayName) {
        this.displayName = displayName;
    }

    public String getDisplayName() {
        return displayName;
    }

    public boolean isOperational() {
        return this == CONNECTED || this == UNSTABLE;
    }
}
