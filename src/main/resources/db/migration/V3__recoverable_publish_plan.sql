-- V3: Recoverable overwrite publish plan state machine and crash recovery metadata
ALTER TABLE upload_job ADD COLUMN publish_phase TEXT NOT NULL DEFAULT 'NONE';
ALTER TABLE upload_job ADD COLUMN target_existed_before_publish INTEGER NOT NULL DEFAULT 0;
ALTER TABLE upload_job ADD COLUMN final_remote_path TEXT;
ALTER TABLE upload_job ADD COLUMN recovery_required INTEGER NOT NULL DEFAULT 0;
ALTER TABLE upload_job ADD COLUMN recovery_reason TEXT;
ALTER TABLE upload_job ADD COLUMN recovery_updated_at TEXT;

CREATE INDEX IF NOT EXISTS idx_upload_job_recovery
    ON upload_job(recovery_required, publish_phase);
