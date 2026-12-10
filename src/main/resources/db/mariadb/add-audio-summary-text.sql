-- Shared summary text, independent of D/S audio artifacts. Retain previous attempts.
CREATE TABLE IF NOT EXISTS message_audio_summary_text (
    tenant_id VARCHAR(100) NOT NULL,
    summary_id VARCHAR(36) NOT NULL,
    request_id VARCHAR(100) NOT NULL,
    source_type VARCHAR(40) NOT NULL,
    source_ref VARCHAR(200) NOT NULL,
    specification_version VARCHAR(40) NOT NULL,
    attempt INTEGER NOT NULL CHECK (attempt > 0),
    status VARCHAR(40) NOT NULL CHECK (status IN ('QUEUED', 'RUNNING', 'COMPLETED', 'FAILED')),
    omni_execution_id VARCHAR(200),
    summary_text TEXT,
    valid_until DATETIME(6),
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (tenant_id, summary_id),
    CONSTRAINT uq_audio_summary_text_attempt UNIQUE
        (tenant_id, source_type, source_ref, specification_version, attempt),
    CONSTRAINT fk_audio_summary_text_request FOREIGN KEY (tenant_id, request_id)
        REFERENCES message_audio_summary_request (tenant_id, request_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
