-- Apply before deploying the no-retry ready-notification worker.
-- Rebuild the table because the original inline CHECK has an anonymous name.
ALTER TABLE message_audio_summary_ready_notification RENAME TO message_audio_summary_ready_notification_old;

CREATE TABLE message_audio_summary_ready_notification (
    tenant_id VARCHAR(100) NOT NULL,
    delivery_id VARCHAR(36) NOT NULL,
    request_id VARCHAR(100) NOT NULL,
    user_id VARCHAR(100) NOT NULL,
    generation_id VARCHAR(36) NOT NULL,
    message_ref VARCHAR(200) NOT NULL,
    audio_ref VARCHAR(200) NOT NULL,
    expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
    status VARCHAR(20) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'ACCEPTED', 'EXPIRED', 'FAILED')),
    next_attempt_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    claim_token VARCHAR(36),
    attempts INTEGER NOT NULL DEFAULT 0,
    accepted_at TIMESTAMP WITH TIME ZONE,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (tenant_id, delivery_id),
    UNIQUE (tenant_id, request_id, user_id, generation_id),
    FOREIGN KEY (tenant_id, request_id)
        REFERENCES message_audio_summary_request (tenant_id, request_id) ON DELETE CASCADE,
    FOREIGN KEY (tenant_id, generation_id)
        REFERENCES message_audio_summary_generation (tenant_id, generation_id) ON DELETE CASCADE
);

INSERT INTO message_audio_summary_ready_notification
    (tenant_id, delivery_id, request_id, user_id, generation_id, message_ref, audio_ref, expires_at,
     status, next_attempt_at, claim_token, attempts, accepted_at, created_at)
SELECT tenant_id, delivery_id, request_id, user_id, generation_id, message_ref, audio_ref, expires_at,
       status, next_attempt_at, claim_token, attempts, accepted_at, created_at
FROM message_audio_summary_ready_notification_old;

DROP TABLE message_audio_summary_ready_notification_old;
CREATE INDEX IF NOT EXISTS ix_audio_summary_ready_pending
    ON message_audio_summary_ready_notification (status, next_attempt_at);
