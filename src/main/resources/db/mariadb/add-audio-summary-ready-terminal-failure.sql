-- Apply before deploying the no-retry ready-notification worker.
-- The old CHECK was declared inline on the status column. MariaDB exposes it
-- as "status" in information_schema, but DROP CONSTRAINT cannot remove it.
-- Re-declaring the column without an inline CHECK removes that old rule.
ALTER TABLE message_audio_summary_ready_notification
    MODIFY COLUMN status VARCHAR(20) NOT NULL DEFAULT 'PENDING';

SELECT COUNT(*) INTO @ready_new_status_check
FROM information_schema.CHECK_CONSTRAINTS
WHERE CONSTRAINT_SCHEMA = DATABASE()
  AND TABLE_NAME = 'message_audio_summary_ready_notification'
  AND CONSTRAINT_NAME = 'chk_audio_summary_ready_status';

SET @ready_add_check = IF(@ready_new_status_check > 0, 'SELECT 1',
    CONCAT('ALTER TABLE message_audio_summary_ready_notification ADD CONSTRAINT chk_audio_summary_ready_status ',
           'CHECK (status IN (''PENDING'', ''ACCEPTED'', ''EXPIRED'', ''FAILED''))'));
PREPARE ready_add_check FROM @ready_add_check;
EXECUTE ready_add_check;
DEALLOCATE PREPARE ready_add_check;
