-- Stop dispatch and drain v1 RUNNING executions before upgrading. Do not replay v1 inputs as v2.
-- Apply after add-audio-summary-execution.sql. Legacy text/files remain historical only.
ALTER TABLE message_audio_summary_generation ADD COLUMN audio_ref VARCHAR(200);
ALTER TABLE message_audio_summary_generation ADD COLUMN generation_finished BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE message_audio_summary_generation ADD COLUMN result_synchronized BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE message_audio_summary_execution ADD COLUMN contract_version INTEGER NOT NULL DEFAULT 1;
ALTER TABLE message_audio_summary_execution MODIFY COLUMN summary_id VARCHAR(36) NULL;

-- One execution may generate both D and S; each generation has one logical audio result.
CREATE TABLE IF NOT EXISTS message_audio_summary_execution_audio (
    tenant_id VARCHAR(100) NOT NULL,
    execution_id VARCHAR(200) NOT NULL,
    generation_id VARCHAR(36) NOT NULL,
    requested_voice_type VARCHAR(1) NOT NULL CHECK (requested_voice_type IN ('D', 'S')),
    voice_type VARCHAR(1),
    audio_ref VARCHAR(200),
    voice_profile_version VARCHAR(200),
    status VARCHAR(40) NOT NULL DEFAULT 'RUNNING' CHECK (status IN ('RUNNING', 'SUCCEEDED', 'FAILED', 'CANCELLED')),
    failure_reason VARCHAR(200),
    PRIMARY KEY (tenant_id, execution_id, requested_voice_type),
    CONSTRAINT uq_audio_summary_execution_audio_generation UNIQUE (tenant_id, generation_id),
    CONSTRAINT uq_audio_summary_logical_audio UNIQUE (tenant_id, audio_ref),
    CONSTRAINT fk_audio_summary_execution_audio_execution FOREIGN KEY (tenant_id, execution_id)
        REFERENCES message_audio_summary_execution (tenant_id, execution_id) ON DELETE CASCADE,
    CONSTRAINT fk_audio_summary_execution_audio_generation FOREIGN KEY (tenant_id, generation_id)
        REFERENCES message_audio_summary_generation (tenant_id, generation_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

-- UI text is immutable per execution/part. ttsText belongs exclusively to Omni.
CREATE TABLE IF NOT EXISTS message_audio_summary_ui_part (
    tenant_id VARCHAR(100) NOT NULL,
    execution_id VARCHAR(200) NOT NULL,
    chunk_index INTEGER NOT NULL CHECK (chunk_index >= 0),
    ui_text TEXT NOT NULL,
    PRIMARY KEY (tenant_id, execution_id, chunk_index),
    CONSTRAINT fk_audio_summary_ui_part_execution FOREIGN KEY (tenant_id, execution_id)
        REFERENCES message_audio_summary_execution (tenant_id, execution_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS message_audio_summary_audio_chunk (
    tenant_id VARCHAR(100) NOT NULL,
    generation_id VARCHAR(36) NOT NULL,
    chunk_index INTEGER NOT NULL CHECK (chunk_index >= 0),
    chunk_ref VARCHAR(1000) NOT NULL,
    format VARCHAR(40) NOT NULL,
    duration_ms BIGINT NOT NULL CHECK (duration_ms >= 0),
    size_bytes BIGINT NOT NULL CHECK (size_bytes > 0),
    expires_at DATETIME(6) NOT NULL,
    PRIMARY KEY (tenant_id, generation_id, chunk_index),
    CONSTRAINT fk_audio_summary_chunk_generation FOREIGN KEY (tenant_id, generation_id)
        REFERENCES message_audio_summary_generation (tenant_id, generation_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
