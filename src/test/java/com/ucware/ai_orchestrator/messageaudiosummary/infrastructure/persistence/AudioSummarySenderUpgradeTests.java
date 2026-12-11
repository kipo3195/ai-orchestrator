package com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class AudioSummarySenderUpgradeTests {
    @Test
    void upgradePreservesExistingRequestsWithoutInventingSenderMetadata() throws Exception {
        var db = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
        try {
            String legacy = new ClassPathResource("db/h2/schema.sql").getContentAsString(StandardCharsets.UTF_8)
                    .replace("    send_id VARCHAR(100),\n", "")
                    .replace("    send_name VARCHAR(255),\n", "");
            new ResourceDatabasePopulator(new ByteArrayResource(legacy.getBytes(StandardCharsets.UTF_8))).execute(db);
            var jdbc = new JdbcTemplate(db);
            jdbc.update("""
                    INSERT INTO message_audio_summary_request
                        (tenant_id, request_id, trigger_id, source_type, source_ref, trigger_type,
                         delivery_mode, request_payload, required_voice_type, status)
                    VALUES ('tenant', 'request', 'trigger', 'MESSAGE', 'message', 'LABEL_MATCHED',
                            'RECIPIENT_PUSH', 'unchanged-input', 'D', 'DETECTED')
                    """);
            new ResourceDatabasePopulator(new ClassPathResource("db/h2/add-audio-summary-sender.sql")).execute(db);
            assertThat(jdbc.queryForMap("SELECT request_payload, send_id, send_name FROM message_audio_summary_request"))
                    .containsEntry("REQUEST_PAYLOAD", "unchanged-input")
                    .containsEntry("SEND_ID", null).containsEntry("SEND_NAME", null);
            jdbc.update("UPDATE message_audio_summary_request SET send_id = ?, send_name = ?", "sender-1", "발신자");
            assertThat(jdbc.queryForMap("SELECT send_id, send_name FROM message_audio_summary_request"))
                    .containsEntry("SEND_ID", "sender-1").containsEntry("SEND_NAME", "발신자");
        } finally {
            db.shutdown();
        }
    }
}
