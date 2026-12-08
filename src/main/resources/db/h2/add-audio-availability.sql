-- Apply once, before deploying code that reads availability, to an existing generation table.
-- Fresh databases use schema.sql and must not run this upgrade.
ALTER TABLE message_audio_summary_generation
    ADD COLUMN availability VARCHAR(40) NOT NULL DEFAULT 'NOT_READY';

ALTER TABLE message_audio_summary_generation
    ADD CONSTRAINT ck_audio_summary_availability CHECK
        (availability IN ('NOT_READY', 'PARTIALLY_AVAILABLE', 'AVAILABLE', 'UNAVAILABLE'));

-- Legacy rows describe whole files only; never infer partially available chunks.
UPDATE message_audio_summary_generation
SET availability = CASE
    WHEN status = 'COMPLETED' AND file_status = 'STORED'
         AND file_ref IS NOT NULL AND TRIM(file_ref) <> ''
         AND valid_until > CURRENT_TIMESTAMP THEN 'AVAILABLE'
    WHEN status IN ('COMPLETED', 'FAILED') OR file_status = 'FAILED' THEN 'UNAVAILABLE'
    ELSE 'NOT_READY'
END;
