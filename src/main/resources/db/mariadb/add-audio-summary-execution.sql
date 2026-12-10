-- Persist immutable Omni requests for correlation and safe recovery.
CREATE TABLE IF NOT EXISTS message_audio_summary_execution (
    tenant_id VARCHAR(100) NOT NULL,
    execution_id VARCHAR(200) NOT NULL,
    generation_id VARCHAR(36) NOT NULL,
    summary_id VARCHAR(36) NOT NULL,
    request_payload LONGTEXT NOT NULL,
    status VARCHAR(40) NOT NULL CHECK (status IN ('RUNNING', 'SUCCEEDED', 'FAILED', 'CANCELLED')),
    next_poll_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (tenant_id, execution_id),
    CONSTRAINT uq_audio_summary_execution_generation UNIQUE (tenant_id, generation_id),
    CONSTRAINT fk_audio_summary_execution_generation FOREIGN KEY (tenant_id, generation_id)
        REFERENCES message_audio_summary_generation (tenant_id, generation_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
