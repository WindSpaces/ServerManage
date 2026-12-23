package com.opsassistant.domain.transfer;

public record HistoryPurgeResult(int deletedCount, int protectedPendingCount) {}
