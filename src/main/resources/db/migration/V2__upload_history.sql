-- V2: Persistent upload job history, checksum metadata, and orphan temp-file recovery
-- Strictly NO passwords, passphrases, or API keys stored.
CREATE TABLE IF NOT EXISTS upload_job (
    id TEXT PRIMARY KEY,
    batch_id TEXT,
    server_id TEXT,
    server_name_snapshot TEXT NOT NULL,
    local_path TEXT NOT NULL,
    local_last_modified_ms INTEGER NOT NULL DEFAULT 0,
    remote_directory TEXT NOT NULL,
    final_name TEXT NOT NULL,
    total_bytes INTEGER NOT NULL DEFAULT 0,
    transferred_bytes INTEGER NOT NULL DEFAULT 0,
    temp_remote_path TEXT,
    backup_remote_path TEXT,
    status TEXT NOT NULL,
    verification_status TEXT NOT NULL DEFAULT 'NONE',
    local_sha256 TEXT,
    remote_sha256 TEXT,
    verification_method TEXT NOT NULL DEFAULT 'NONE',
    created_at TEXT NOT NULL,
    started_at TEXT,
    finished_at TEXT,
    error_summary TEXT
);

CREATE INDEX IF NOT EXISTS idx_upload_job_created_at ON upload_job(created_at DESC);
CREATE INDEX IF NOT EXISTS idx_upload_job_server_id ON upload_job(server_id);
CREATE INDEX IF NOT EXISTS idx_upload_job_status ON upload_job(status);
