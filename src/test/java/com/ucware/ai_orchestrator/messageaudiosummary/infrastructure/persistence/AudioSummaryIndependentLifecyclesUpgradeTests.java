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

class AudioSummaryIndependentLifecyclesUpgradeTests {
    @Test
    void upgradeRestoresAliasRequestsAndPreservesSharedAudioAndExistingDelivery() throws Exception {
        var db = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
        try {
            String legacy = new ClassPathResource("db/h2/schema.sql").getContentAsString(StandardCharsets.UTF_8);
            int start = legacy.indexOf("-- Serialize generation reuse/creation");
            int end = legacy.indexOf("-- Durable generation work", start);
            legacy = legacy.substring(0, start) + legacy.substring(end);
            new ResourceDatabasePopulator(new ByteArrayResource(legacy.getBytes(StandardCharsets.UTF_8))).execute(db);
            var jdbc = new JdbcTemplate(db);
            jdbc.execute("ALTER TABLE message_audio_summary_request ADD CONSTRAINT uq_audio_summary_source UNIQUE (tenant_id, source_type, source_ref, trigger_type)");
            jdbc.execute("ALTER TABLE message_audio_summary_identity ADD CONSTRAINT uq_audio_summary_identity_trigger UNIQUE (tenant_id, trigger_id)");
            jdbc.update("""
                    INSERT INTO message_audio_summary_request
                        (tenant_id, request_id, trigger_id, source_type, source_ref, trigger_type, delivery_mode,
                         request_payload, required_voice_type, status, send_id, send_name)
                    VALUES ('tenant', '1111', 'trigger-1', 'MESSAGE', 'message', 'LABEL_MATCHED',
                            'RECIPIENT_PUSH', 'original-input', 'D', 'DETECTED', 'sender', '발신자')
                    """);
            jdbc.update("""
                    INSERT INTO message_audio_summary_identity
                        (tenant_id, request_id, trigger_id, canonical_request_id, request_payload)
                    VALUES ('tenant', '1111', 'trigger-1', '1111', 'original-input'),
                           ('tenant', '2222', 'trigger-2', '1111', 'alias-input')
                    """);
            jdbc.update("""
                    INSERT INTO message_audio_summary_recipient (tenant_id, request_id, user_id, eligible)
                    VALUES ('tenant', '1111', 'user', TRUE)
                    """);
            jdbc.update("""
                    INSERT INTO message_audio_summary_generation
                        (tenant_id, generation_id, source_type, source_ref, voice_type, specification_version,
                         attempt, status, file_status, audio_ref)
                    VALUES ('tenant', 'generation', 'MESSAGE', 'message', 'D', 'v2', 1, 'RUNNING', 'PENDING', 'audio')
                    """);
            jdbc.update("""
                    INSERT INTO message_audio_summary_request_audio (tenant_id, request_id, voice_type, generation_id)
                    VALUES ('tenant', '1111', 'D', 'generation')
                    """);
            jdbc.update("""
                    INSERT INTO message_audio_summary_ready_notification
                        (tenant_id, delivery_id, request_id, user_id, generation_id, message_ref, audio_ref, expires_at)
                    VALUES ('tenant', 'delivery', '1111', 'user', 'generation', 'message', 'audio', TIMESTAMP '2099-01-01 00:00:00')
                    """);

            new ResourceDatabasePopulator(new ClassPathResource("db/h2/add-audio-summary-independent-lifecycles.sql")).execute(db);

            assertThat(jdbc.queryForMap("SELECT request_payload, send_id, send_name FROM message_audio_summary_request WHERE request_id = '2222'"))
                    .containsEntry("REQUEST_PAYLOAD", "alias-input").containsEntry("SEND_ID", "sender")
                    .containsEntry("SEND_NAME", "발신자");
            assertThat(jdbc.queryForObject("SELECT canonical_request_id FROM message_audio_summary_identity WHERE request_id = '2222'", String.class)).isEqualTo("2222");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_recipient WHERE eligible = TRUE", Integer.class)).isEqualTo(2);
            assertThat(jdbc.queryForList("SELECT generation_id FROM message_audio_summary_request_audio", String.class)).containsExactly("generation", "generation");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_generation", Integer.class)).isEqualTo(1);
            assertThat(jdbc.queryForMap("SELECT delivery_id, request_id, audio_ref FROM message_audio_summary_ready_notification"))
                    .containsEntry("DELIVERY_ID", "delivery").containsEntry("REQUEST_ID", "1111").containsEntry("AUDIO_REF", "audio");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_source_lock", Integer.class)).isEqualTo(1);
            // New requests may now share both the source and trigger ID.
            jdbc.update("""
                    INSERT INTO message_audio_summary_request
                        (tenant_id, request_id, trigger_id, source_type, source_ref, trigger_type, delivery_mode,
                         request_payload, required_voice_type, status)
                    VALUES ('tenant', '3333', 'trigger-1', 'MESSAGE', 'message', 'LABEL_MATCHED',
                            'RECIPIENT_PUSH', 'new-input', 'D', 'DETECTED')
                    """);
            jdbc.update("""
                    INSERT INTO message_audio_summary_identity
                        (tenant_id, request_id, trigger_id, canonical_request_id, request_payload)
                    VALUES ('tenant', '3333', 'trigger-1', '3333', 'new-input')
                    """);
        } finally {
            db.shutdown();
        }
    }
}
