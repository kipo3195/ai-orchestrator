CREATE TABLE IF NOT EXISTS ai_global_policy (
    tenant_id VARCHAR(100) PRIMARY KEY,
    enabled BOOLEAN NOT NULL
);

CREATE TABLE IF NOT EXISTS ai_feature_policy (
    tenant_id VARCHAR(100) NOT NULL,
    feature_key VARCHAR(100) NOT NULL,
    enabled BOOLEAN NOT NULL,
    PRIMARY KEY (tenant_id, feature_key)
);

CREATE TABLE IF NOT EXISTS ai_user_policy (
    tenant_id VARCHAR(100) NOT NULL,
    user_id VARCHAR(100) NOT NULL,
    enabled BOOLEAN NOT NULL,
    PRIMARY KEY (tenant_id, user_id)
);

CREATE TABLE IF NOT EXISTS returned_message_request (
    tenant_id VARCHAR(100) NOT NULL,
    request_id VARCHAR(100) NOT NULL,
    trigger_id VARCHAR(100) NOT NULL,
    user_id VARCHAR(100) NOT NULL,
    absence_period_id VARCHAR(100) NOT NULL,
    offline_since TIMESTAMP WITH TIME ZONE NOT NULL,
    returned_at TIMESTAMP WITH TIME ZONE NOT NULL,
    trigger_expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
    target_ref VARCHAR(200) NOT NULL,
    connection_type INTEGER NOT NULL,
    status VARCHAR(40) NOT NULL,
    message_selection_ref VARCHAR(300),
    unread_count INTEGER,
    selected_at TIMESTAMP WITH TIME ZONE,
    selection_expires_at TIMESTAMP WITH TIME ZONE,
    confirmation_id VARCHAR(100),
    confirmation_expires_at TIMESTAMP WITH TIME ZONE,
    execution_id VARCHAR(100),
    result_payload TEXT,
    delivery_id VARCHAR(100),
    delivery_retry_count INTEGER NOT NULL DEFAULT 0,
    failure_stage VARCHAR(40),
    failure_reason VARCHAR(200),
    claim_owner VARCHAR(100),
    claim_until TIMESTAMP WITH TIME ZONE,
    client_event_state VARCHAR(40),
    client_event_id VARCHAR(100),
    client_event_revision BIGINT,
    client_event_occurred_at TIMESTAMP WITH TIME ZONE,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (tenant_id, request_id),
    CONSTRAINT uq_returned_message_absence
        UNIQUE (tenant_id, user_id, absence_period_id),
    CONSTRAINT uq_returned_message_trigger
        UNIQUE (tenant_id, trigger_id)
);

ALTER TABLE returned_message_request
    ADD COLUMN IF NOT EXISTS delivery_retry_count INTEGER NOT NULL DEFAULT 0;

ALTER TABLE returned_message_request
    ADD COLUMN IF NOT EXISTS client_event_state VARCHAR(40);

ALTER TABLE returned_message_request
    ADD COLUMN IF NOT EXISTS client_event_id VARCHAR(100);

ALTER TABLE returned_message_request
    ADD COLUMN IF NOT EXISTS client_event_revision BIGINT;

ALTER TABLE returned_message_request
    ADD COLUMN IF NOT EXISTS client_event_occurred_at TIMESTAMP WITH TIME ZONE;

UPDATE returned_message_request
SET client_event_state = CASE status
        WHEN 'AWAITING_CONFIRMATION' THEN 'AWAITING_CONFIRMATION'
        WHEN 'PROCESSING' THEN 'PROCESSING'
        WHEN 'DELIVERY_PENDING' THEN 'TOPICS_READY'
        WHEN 'COMPLETED' THEN 'TOPICS_READY'
        WHEN 'DECLINED' THEN 'DECLINED'
        WHEN 'EXPIRED' THEN 'EXPIRED'
        WHEN 'BLOCKED_BY_POLICY' THEN 'UNAVAILABLE'
        WHEN 'SKIPPED_NO_MESSAGES' THEN 'UNAVAILABLE'
        WHEN 'FAILED' THEN 'FAILED'
        WHEN 'DELIVERY_FAILED' THEN 'FAILED'
        WHEN 'CANCELLED' THEN 'CANCELLED'
    END,
    client_event_id = CAST(RANDOM_UUID() AS VARCHAR),
    client_event_revision = 1,
    client_event_occurred_at = updated_at
WHERE client_event_id IS NULL
  AND status <> 'DETECTED';

CREATE INDEX IF NOT EXISTS idx_returned_message_expiration
    ON returned_message_request (status, confirmation_expires_at);

CREATE INDEX IF NOT EXISTS idx_returned_message_recovery
    ON returned_message_request (status, claim_until, updated_at);

CREATE TABLE IF NOT EXISTS returned_message_selection (
    selection_ref VARCHAR(36) PRIMARY KEY,
    request_id VARCHAR(100) NOT NULL,
    tenant_id VARCHAR(100) NOT NULL,
    user_id VARCHAR(100) NOT NULL,
    absence_period_id VARCHAR(100) NOT NULL,
    selected_at TIMESTAMP WITH TIME ZONE NOT NULL,
    expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_returned_message_selection_request
        UNIQUE (tenant_id, request_id),
    CONSTRAINT fk_returned_message_selection_request
        FOREIGN KEY (tenant_id, request_id)
        REFERENCES returned_message_request (tenant_id, request_id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_returned_message_selection_expiration
    ON returned_message_selection (expires_at);

CREATE TABLE IF NOT EXISTS returned_message_selection_item (
    selection_ref VARCHAR(36) NOT NULL,
    sequence_no INTEGER NOT NULL,
    source_system VARCHAR(50) NOT NULL,
    source_item_type VARCHAR(40) NOT NULL,
    source_item_key VARCHAR(200) NOT NULL,
    source_item_subject TEXT,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (selection_ref, sequence_no),
    CONSTRAINT uq_returned_message_selection_item
        UNIQUE (selection_ref, source_system, source_item_type, source_item_key),
    CONSTRAINT fk_returned_message_selection_item
        FOREIGN KEY (selection_ref)
        REFERENCES returned_message_selection (selection_ref)
        ON DELETE CASCADE
);

ALTER TABLE returned_message_selection_item
    ADD COLUMN IF NOT EXISTS source_item_subject TEXT;

ALTER TABLE returned_message_request
    ADD COLUMN IF NOT EXISTS result_payload TEXT;


CREATE TABLE IF NOT EXISTS returned_message_assessment_reason (
    tenant_id VARCHAR(100) NOT NULL,
    request_id VARCHAR(100) NOT NULL,
    execution_id VARCHAR(100) NOT NULL,
    message_ref VARCHAR(200) NOT NULL,
    priority VARCHAR(20) NOT NULL,
    priority_reason VARCHAR(50) NULL,
    reply_required BOOLEAN NOT NULL,
    reply_reason VARCHAR(50) NULL,
    action_required BOOLEAN NOT NULL,
    action_reason VARCHAR(50) NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (tenant_id, request_id, execution_id, message_ref),
    CONSTRAINT fk_returned_message_assessment_reason_request
        FOREIGN KEY (tenant_id, request_id)
        REFERENCES returned_message_request (tenant_id, request_id)
        ON DELETE CASCADE
);


-- Label-triggered message audio summary acceptance (generation is a later phase).
CREATE TABLE IF NOT EXISTS message_audio_summary_request (
    tenant_id VARCHAR(100) NOT NULL,
    request_id VARCHAR(100) NOT NULL,
    trigger_id VARCHAR(100) NOT NULL,
    source_type VARCHAR(40) NOT NULL,
    source_ref VARCHAR(200) NOT NULL,
    trigger_type VARCHAR(40) NOT NULL,
    delivery_mode VARCHAR(40) NOT NULL,
    request_payload TEXT NOT NULL,
    send_id VARCHAR(100),
    send_name VARCHAR(255),
    required_voice_type VARCHAR(1) NOT NULL,
    status VARCHAR(40) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (tenant_id, request_id)
);

CREATE TABLE IF NOT EXISTS message_audio_summary_recipient (
    tenant_id VARCHAR(100) NOT NULL,
    request_id VARCHAR(100) NOT NULL,
    user_id VARCHAR(100) NOT NULL,
    eligible BOOLEAN NOT NULL,
    reason VARCHAR(100),
    PRIMARY KEY (tenant_id, request_id, user_id),
    CONSTRAINT fk_audio_summary_recipient_request FOREIGN KEY (tenant_id, request_id)
        REFERENCES message_audio_summary_request (tenant_id, request_id) ON DELETE CASCADE
);

-- Bind each request ID to its immutable input. Trigger IDs may be shared.
CREATE TABLE IF NOT EXISTS message_audio_summary_identity (
    tenant_id VARCHAR(100) NOT NULL,
    request_id VARCHAR(100) NOT NULL,
    trigger_id VARCHAR(100) NOT NULL,
    canonical_request_id VARCHAR(100) NOT NULL,
    request_payload TEXT NOT NULL,
    PRIMARY KEY (tenant_id, request_id),
    CONSTRAINT fk_audio_summary_identity_request FOREIGN KEY (tenant_id, canonical_request_id)
        REFERENCES message_audio_summary_request (tenant_id, request_id) ON DELETE CASCADE
);


-- Serialize generation reuse/creation and execution preparation across independent requests.
CREATE TABLE IF NOT EXISTS message_audio_summary_source_lock (
    tenant_id VARCHAR(100) NOT NULL,
    source_type VARCHAR(40) NOT NULL,
    source_ref VARCHAR(200) NOT NULL,
    PRIMARY KEY (tenant_id, source_type, source_ref)
);

-- Durable generation work, independent of trigger/request identities. No external calls in acceptance.
CREATE TABLE IF NOT EXISTS message_audio_summary_generation (
    tenant_id VARCHAR(100) NOT NULL,
    generation_id VARCHAR(36) NOT NULL,
    source_type VARCHAR(40) NOT NULL,
    source_ref VARCHAR(200) NOT NULL,
    voice_type VARCHAR(1) NOT NULL CHECK (voice_type IN ('D', 'S')),
    specification_version VARCHAR(40) NOT NULL,
    attempt INTEGER NOT NULL CHECK (attempt > 0),
    status VARCHAR(40) NOT NULL CHECK (status IN ('QUEUED', 'RUNNING', 'COMPLETED', 'FAILED')),
    file_status VARCHAR(40) NOT NULL CHECK (file_status IN ('PENDING', 'CONVERTING', 'STORED', 'FAILED')),
    availability VARCHAR(40) NOT NULL DEFAULT 'NOT_READY',
    CONSTRAINT ck_audio_summary_availability CHECK
        (availability IN ('NOT_READY', 'PARTIALLY_AVAILABLE', 'AVAILABLE', 'UNAVAILABLE')),
    omni_execution_id VARCHAR(200),
    file_ref VARCHAR(1000), -- legacy whole-file reference; v2 uses audio_ref and audio_chunk
    audio_ref VARCHAR(200),
    generation_finished BOOLEAN NOT NULL DEFAULT FALSE,
    result_synchronized BOOLEAN NOT NULL DEFAULT FALSE,
    valid_until TIMESTAMP WITH TIME ZONE,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (tenant_id, generation_id),
    CONSTRAINT uq_audio_summary_generation_attempt UNIQUE
        (tenant_id, source_type, source_ref, voice_type, specification_version, attempt)
);

CREATE TABLE IF NOT EXISTS message_audio_summary_request_audio (
    tenant_id VARCHAR(100) NOT NULL,
    request_id VARCHAR(100) NOT NULL,
    voice_type VARCHAR(1) NOT NULL CHECK (voice_type IN ('D', 'S')),
    generation_id VARCHAR(36) NOT NULL,
    PRIMARY KEY (tenant_id, request_id, voice_type),
    CONSTRAINT fk_audio_summary_audio_request FOREIGN KEY (tenant_id, request_id)
        REFERENCES message_audio_summary_request (tenant_id, request_id) ON DELETE CASCADE,
    CONSTRAINT fk_audio_summary_audio_generation FOREIGN KEY (tenant_id, generation_id)
        REFERENCES message_audio_summary_generation (tenant_id, generation_id)
);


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
    valid_until TIMESTAMP WITH TIME ZONE,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (tenant_id, summary_id),
    CONSTRAINT uq_audio_summary_text_attempt UNIQUE
        (tenant_id, source_type, source_ref, specification_version, attempt),
    CONSTRAINT fk_audio_summary_text_request FOREIGN KEY (tenant_id, request_id)
        REFERENCES message_audio_summary_request (tenant_id, request_id) ON DELETE CASCADE
);

-- Persist immutable Omni requests for correlation and safe recovery.
CREATE TABLE IF NOT EXISTS message_audio_summary_execution (
    tenant_id VARCHAR(100) NOT NULL,
    execution_id VARCHAR(200) NOT NULL,
    generation_id VARCHAR(36) NOT NULL,
    summary_id VARCHAR(36), -- legacy v1 only
    contract_version INTEGER NOT NULL DEFAULT 2,
    request_payload CLOB NOT NULL,
    status VARCHAR(40) NOT NULL CHECK (status IN ('RUNNING', 'SUCCEEDED', 'FAILED', 'CANCELLED')),
    poll_attempts INTEGER NOT NULL DEFAULT 0,
    next_poll_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (tenant_id, execution_id),
    CONSTRAINT uq_audio_summary_execution_generation UNIQUE (tenant_id, generation_id),
    CONSTRAINT fk_audio_summary_execution_generation FOREIGN KEY (tenant_id, generation_id)
        REFERENCES message_audio_summary_generation (tenant_id, generation_id) ON DELETE CASCADE
);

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
);

-- UI text is immutable per execution/part. ttsText belongs exclusively to Omni.
CREATE TABLE IF NOT EXISTS message_audio_summary_ui_part (
    tenant_id VARCHAR(100) NOT NULL,
    execution_id VARCHAR(200) NOT NULL,
    chunk_index INTEGER NOT NULL CHECK (chunk_index >= 0),
    ui_text TEXT NOT NULL,
    PRIMARY KEY (tenant_id, execution_id, chunk_index),
    CONSTRAINT fk_audio_summary_ui_part_execution FOREIGN KEY (tenant_id, execution_id)
        REFERENCES message_audio_summary_execution (tenant_id, execution_id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS message_audio_summary_audio_chunk (
    tenant_id VARCHAR(100) NOT NULL,
    generation_id VARCHAR(36) NOT NULL,
    chunk_index INTEGER NOT NULL CHECK (chunk_index >= 0),
    chunk_ref VARCHAR(1000) NOT NULL,
    format VARCHAR(40) NOT NULL,
    duration_ms BIGINT NOT NULL CHECK (duration_ms >= 0),
    size_bytes BIGINT NOT NULL CHECK (size_bytes > 0),
    expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
    PRIMARY KEY (tenant_id, generation_id, chunk_index),
    CONSTRAINT fk_audio_summary_chunk_generation FOREIGN KEY (tenant_id, generation_id)
        REFERENCES message_audio_summary_generation (tenant_id, generation_id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS message_audio_summary_test_message (
    tenant_id VARCHAR(100) NOT NULL,
    message_ref VARCHAR(200) NOT NULL,
    message_payload CLOB NOT NULL,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
    PRIMARY KEY (tenant_id, message_ref)
);

-- Apply after add-audio-summary-chunks.sql. Stores Ingress acceptance only, not FCM status.
CREATE TABLE IF NOT EXISTS message_audio_summary_ready_notification (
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
    CONSTRAINT uq_audio_summary_ready_recipient UNIQUE (tenant_id, request_id, user_id, generation_id),
    CONSTRAINT fk_audio_summary_ready_request FOREIGN KEY (tenant_id, request_id)
        REFERENCES message_audio_summary_request (tenant_id, request_id) ON DELETE CASCADE,
    CONSTRAINT fk_audio_summary_ready_generation FOREIGN KEY (tenant_id, generation_id)
        REFERENCES message_audio_summary_generation (tenant_id, generation_id) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS ix_audio_summary_ready_pending ON message_audio_summary_ready_notification (status, next_attempt_at);

-- Lifecycle event metadata is separate from per-recipient Ingress delivery attempts.
CREATE TABLE IF NOT EXISTS message_audio_summary_ready_event (
    tenant_id VARCHAR(100) NOT NULL,
    request_id VARCHAR(100) NOT NULL,
    generation_id VARCHAR(36) NOT NULL,
    event_id VARCHAR(36) NOT NULL,
    revision BIGINT NOT NULL CHECK (revision = 1),
    state VARCHAR(20) NOT NULL CHECK (state = 'READY'),
    occurred_at TIMESTAMP WITH TIME ZONE NOT NULL,
    PRIMARY KEY (tenant_id, request_id, generation_id),
    CONSTRAINT uq_audio_summary_ready_event_id UNIQUE (event_id),
    CONSTRAINT fk_audio_summary_ready_event_request FOREIGN KEY (tenant_id, request_id)
        REFERENCES message_audio_summary_request (tenant_id, request_id) ON DELETE CASCADE,
    CONSTRAINT fk_audio_summary_ready_event_generation FOREIGN KEY (tenant_id, generation_id)
        REFERENCES message_audio_summary_generation (tenant_id, generation_id) ON DELETE CASCADE
);
