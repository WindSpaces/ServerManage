-- V4: P3 Product Loop & Knowledge Governance
-- Adds KB revision/review columns, knowledge_revision, upgrade_task, rag_feedback, and rag_missed_query.
-- Strictly NO plaintext credentials stored in any P3 table.

ALTER TABLE knowledge_entry ADD COLUMN review_due_at TEXT;
ALTER TABLE knowledge_entry ADD COLUMN review_interval_days INTEGER;
ALTER TABLE knowledge_entry ADD COLUMN content_sha256 TEXT;
ALTER TABLE knowledge_entry ADD COLUMN current_version INTEGER NOT NULL DEFAULT 1;

CREATE TABLE IF NOT EXISTS knowledge_revision (
    id TEXT PRIMARY KEY,
    entry_id TEXT NOT NULL,
    version_number INTEGER NOT NULL,
    title TEXT NOT NULL,
    app_name TEXT NOT NULL,
    server_tags TEXT NOT NULL DEFAULT '[]',
    applicable_version TEXT NOT NULL DEFAULT '',
    status TEXT NOT NULL,
    content_markdown TEXT NOT NULL,
    notes TEXT NOT NULL DEFAULT '',
    change_summary TEXT NOT NULL DEFAULT '',
    content_sha256 TEXT NOT NULL DEFAULT '',
    created_at TEXT NOT NULL,
    FOREIGN KEY (entry_id) REFERENCES knowledge_entry(id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_knowledge_revision_entry_ver
    ON knowledge_revision(entry_id, version_number DESC);

CREATE TABLE IF NOT EXISTS upgrade_task (
    id TEXT PRIMARY KEY,
    manual_id TEXT,
    manual_title_snapshot TEXT NOT NULL DEFAULT '',
    manual_version INTEGER NOT NULL DEFAULT 0,
    manual_status_snapshot TEXT NOT NULL DEFAULT 'DRAFT',
    manual_snapshot TEXT NOT NULL DEFAULT '',
    manual_snapshot_at TEXT,
    server_id TEXT,
    server_name_snapshot TEXT NOT NULL DEFAULT '',
    server_tags_snapshot TEXT NOT NULL DEFAULT '[]',
    app_name TEXT NOT NULL DEFAULT '',
    source_version TEXT NOT NULL DEFAULT '',
    target_version TEXT NOT NULL DEFAULT '',
    remote_directory TEXT NOT NULL DEFAULT '/',
    local_files_json TEXT NOT NULL DEFAULT '[]',
    upload_job_ids_json TEXT NOT NULL DEFAULT '[]',
    checklist_json TEXT NOT NULL DEFAULT '[]',
    rollback_notes TEXT NOT NULL DEFAULT '',
    operator_name TEXT NOT NULL DEFAULT '',
    status TEXT NOT NULL DEFAULT 'IN_PROGRESS',
    failure_reason TEXT NOT NULL DEFAULT '',
    notes TEXT NOT NULL DEFAULT '',
    evidence_paths_json TEXT NOT NULL DEFAULT '[]',
    manually_verified INTEGER NOT NULL DEFAULT 0,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    completed_at TEXT
);

CREATE INDEX IF NOT EXISTS idx_upgrade_task_status_updated
    ON upgrade_task(status, updated_at DESC);
CREATE INDEX IF NOT EXISTS idx_upgrade_task_manual_id
    ON upgrade_task(manual_id);

CREATE TABLE IF NOT EXISTS rag_feedback (
    id TEXT PRIMARY KEY,
    question TEXT NOT NULL,
    answer_summary TEXT NOT NULL DEFAULT '',
    feedback_type TEXT NOT NULL,
    comment TEXT NOT NULL DEFAULT '',
    search_mode TEXT NOT NULL DEFAULT '',
    verified_knowledge_used INTEGER NOT NULL DEFAULT 0,
    created_at TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_rag_feedback_created
    ON rag_feedback(created_at DESC);

CREATE TABLE IF NOT EXISTS rag_missed_query (
    id TEXT PRIMARY KEY,
    question TEXT NOT NULL,
    normalized_question TEXT NOT NULL UNIQUE,
    app_filter TEXT NOT NULL DEFAULT '',
    server_filter TEXT NOT NULL DEFAULT '',
    version_filter TEXT NOT NULL DEFAULT '',
    hit_count INTEGER NOT NULL DEFAULT 1,
    last_asked_at TEXT NOT NULL,
    resolved_entry_id TEXT
);

CREATE INDEX IF NOT EXISTS idx_rag_missed_query_last_asked
    ON rag_missed_query(last_asked_at DESC);
