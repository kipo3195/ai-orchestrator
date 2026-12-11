-- Apply once before deploying sender metadata support. Existing rows retain NULL sender values.
ALTER TABLE message_audio_summary_request ADD COLUMN send_id VARCHAR(100);
ALTER TABLE message_audio_summary_request ADD COLUMN send_name VARCHAR(255);
