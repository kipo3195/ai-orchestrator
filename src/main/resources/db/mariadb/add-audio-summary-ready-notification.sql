-- Apply after add-audio-summary-chunks.sql. Stores Ingress acceptance only, not FCM status.
CREATE TABLE IF NOT EXISTS message_audio_summary_ready_notification (
    tenant_id VARCHAR(100) NOT NULL,
    delivery_id VARCHAR(36) NOT NULL,
    request_id VARCHAR(100) NOT NULL,
    user_id VARCHAR(100) NOT NULL,
    generation_id VARCHAR(36) NOT NULL,
    message_ref VARCHAR(200) NOT NULL,
    audio_ref VARCHAR(200) NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    status VARCHAR(20) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'ACCEPTED', 'EXPIRED')),
    next_attempt_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    claim_token VARCHAR(36),
    attempts INTEGER NOT NULL DEFAULT 0,
    accepted_at DATETIME(6),
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (tenant_id, delivery_id),
    CONSTRAINT uq_audio_summary_ready_recipient UNIQUE (tenant_id, request_id, user_id, generation_id),
    CONSTRAINT fk_audio_summary_ready_request FOREIGN KEY (tenant_id, request_id)
        REFERENCES message_audio_summary_request (tenant_id, request_id) ON DELETE CASCADE,
    CONSTRAINT fk_audio_summary_ready_generation FOREIGN KEY (tenant_id, generation_id)
        REFERENCES message_audio_summary_generation (tenant_id, generation_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE INDEX IF NOT EXISTS ix_audio_summary_ready_pending ON message_audio_summary_ready_notification (status, next_attempt_at);
