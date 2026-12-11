-- Stop Orchestrator instances before applying. Apply after ready-notification, sender and independent-lifecycle migrations.
-- Lifecycle event metadata is separate from per-recipient Ingress delivery attempts.
CREATE TABLE IF NOT EXISTS message_audio_summary_ready_event (
    tenant_id VARCHAR(100) NOT NULL,
    request_id VARCHAR(100) NOT NULL,
    generation_id VARCHAR(36) NOT NULL,
    event_id VARCHAR(36) NOT NULL,
    revision BIGINT NOT NULL CHECK (revision = 1),
    state VARCHAR(20) NOT NULL CHECK (state = 'READY'),
    occurred_at DATETIME(6) NOT NULL,
    PRIMARY KEY (tenant_id, request_id, generation_id),
    CONSTRAINT uq_audio_summary_ready_event_id UNIQUE (event_id),
    CONSTRAINT fk_audio_summary_ready_event_request FOREIGN KEY (tenant_id, request_id)
        REFERENCES message_audio_summary_request (tenant_id, request_id) ON DELETE CASCADE,
    CONSTRAINT fk_audio_summary_ready_event_generation FOREIGN KEY (tenant_id, generation_id)
        REFERENCES message_audio_summary_generation (tenant_id, generation_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

-- Correct installations that used a D/S or generation counter for client revisions.
ALTER TABLE message_audio_summary_ready_event DROP INDEX IF EXISTS uq_audio_summary_ready_event_revision;
UPDATE message_audio_summary_ready_event SET revision = 1 WHERE revision <> 1;
DROP TABLE IF EXISTS message_audio_summary_ready_revision;

-- Preserve delivery IDs, attempts, receipt status and expiry for existing notifications.
INSERT INTO message_audio_summary_ready_event
    (tenant_id, request_id, generation_id, event_id, revision, state, occurred_at)
SELECT legacy.tenant_id, legacy.request_id, legacy.generation_id, UUID(), 1, 'READY', legacy.occurred_at
FROM (
    SELECT tenant_id, request_id, generation_id, MIN(created_at) AS occurred_at
    FROM message_audio_summary_ready_notification
    GROUP BY tenant_id, request_id, generation_id
) legacy
WHERE NOT EXISTS (
    SELECT 1 FROM message_audio_summary_ready_event e
    WHERE e.tenant_id = legacy.tenant_id AND e.request_id = legacy.request_id AND e.generation_id = legacy.generation_id
);
