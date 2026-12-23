package com.opsassistant.domain.transfer;

public record PublishPlanCheckpoint(
        PublishPhase phase,
        boolean targetExistedBeforePublish,
        String finalRemotePath,
        String tempRemotePath,
        String backupRemotePath,
        boolean recoveryRequired,
        String recoveryReason
) {}
