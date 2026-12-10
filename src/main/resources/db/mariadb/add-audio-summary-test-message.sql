CREATE TABLE IF NOT EXISTS message_audio_summary_test_message (
    tenant_id VARCHAR(100) NOT NULL,
    message_ref VARCHAR(200) NOT NULL,
    message_payload LONGTEXT NOT NULL,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
    PRIMARY KEY (tenant_id, message_ref)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
