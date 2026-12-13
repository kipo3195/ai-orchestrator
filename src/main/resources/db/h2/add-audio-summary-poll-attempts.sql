-- Apply before deploying bounded audio summary polling. Existing executions start at zero attempts.
ALTER TABLE message_audio_summary_execution ADD COLUMN poll_attempts INTEGER NOT NULL DEFAULT 0;
