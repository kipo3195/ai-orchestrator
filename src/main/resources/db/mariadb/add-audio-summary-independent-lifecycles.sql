-- Stop Orchestrator instances before applying once, after add-audio-summary-sender.sql.
-- Requests remain independent; generations, chunks and existing delivery IDs are preserved.
ALTER TABLE message_audio_summary_request DROP INDEX uq_audio_summary_source;
ALTER TABLE message_audio_summary_identity DROP INDEX uq_audio_summary_identity_trigger;

CREATE TABLE IF NOT EXISTS message_audio_summary_source_lock (
    tenant_id VARCHAR(100) NOT NULL,
    source_type VARCHAR(40) NOT NULL,
    source_ref VARCHAR(200) NOT NULL,
    PRIMARY KEY (tenant_id, source_type, source_ref)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
INSERT INTO message_audio_summary_source_lock (tenant_id, source_type, source_ref)
SELECT DISTINCT tenant_id, source_type, source_ref FROM message_audio_summary_request;

-- Materialize historical alias request IDs before changing their identity mappings.
INSERT INTO message_audio_summary_request
    (tenant_id, request_id, trigger_id, source_type, source_ref, trigger_type, delivery_mode,
     request_payload, required_voice_type, status, created_at, send_id, send_name)
SELECT i.tenant_id, i.request_id, i.trigger_id, r.source_type, r.source_ref, r.trigger_type,
       r.delivery_mode, i.request_payload, r.required_voice_type, r.status, r.created_at, r.send_id, r.send_name
FROM message_audio_summary_identity i
JOIN message_audio_summary_request r ON r.tenant_id = i.tenant_id AND r.request_id = i.canonical_request_id
WHERE i.request_id <> i.canonical_request_id;

INSERT INTO message_audio_summary_recipient (tenant_id, request_id, user_id, eligible, reason)
SELECT i.tenant_id, i.request_id, r.user_id, r.eligible, r.reason
FROM message_audio_summary_identity i
JOIN message_audio_summary_recipient r ON r.tenant_id = i.tenant_id AND r.request_id = i.canonical_request_id
WHERE i.request_id <> i.canonical_request_id;

INSERT INTO message_audio_summary_request_audio (tenant_id, request_id, voice_type, generation_id)
SELECT i.tenant_id, i.request_id, a.voice_type, a.generation_id
FROM message_audio_summary_identity i
JOIN message_audio_summary_request_audio a ON a.tenant_id = i.tenant_id AND a.request_id = i.canonical_request_id
WHERE i.request_id <> i.canonical_request_id;

UPDATE message_audio_summary_identity SET canonical_request_id = request_id
WHERE request_id <> canonical_request_id;
