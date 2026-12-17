package com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class AudioSummaryReadyEventUpgradeTests {
    @Test
    void backfillsStableEventsAndGroupsPendingDeliveriesWithoutChangingStoredRecipientIds() throws Exception {
        var db = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
        try {
            String schema = new ClassPathResource("db/h2/schema.sql").getContentAsString(StandardCharsets.UTF_8);
            String legacy = schema.substring(0, schema.indexOf("-- Lifecycle event metadata"))
                    .replace("('PENDING', 'ACCEPTED', 'EXPIRED', 'FAILED')",
                            "('PENDING', 'ACCEPTED', 'EXPIRED')");
            new ResourceDatabasePopulator(new ByteArrayResource(legacy.getBytes(StandardCharsets.UTF_8))).execute(db);
            var jdbc = new JdbcTemplate(db);
            jdbc.update("""
                    INSERT INTO message_audio_summary_request
                        (tenant_id, request_id, trigger_id, source_type, source_ref, trigger_type,
                         delivery_mode, request_payload, required_voice_type, status)
                    VALUES ('tenant', 'request', 'trigger', 'MESSAGE', 'message', 'LABEL_MATCHED',
                            'RECIPIENT_PUSH', '{}', 'A', 'DETECTED'),
                           ('tenant', 'waiting', 'trigger-2', 'MESSAGE', 'other', 'LABEL_MATCHED',
                            'RECIPIENT_PUSH', '{}', 'D', 'DETECTED')
                    """);
            for (String type : new String[]{"D", "S"}) {
                jdbc.update("""
                        INSERT INTO message_audio_summary_generation
                            (tenant_id, generation_id, source_type, source_ref, voice_type, specification_version,
                             attempt, status, file_status, audio_ref)
                        VALUES ('tenant', ?, 'MESSAGE', 'message', ?, 'v2', 1, 'RUNNING', 'PENDING', ?)
                        """, type, type, "audio-" + type);
                jdbc.update("""
                        INSERT INTO message_audio_summary_request_audio (tenant_id, request_id, voice_type, generation_id)
                        VALUES ('tenant', 'request', ?, ?)
                        """, type, type);
            }
            for (String user : new String[]{"user-d1", "user-d2", "user-s"}) {
                String generation = user.startsWith("user-d") ? "D" : "S";
                jdbc.update("""
                        INSERT INTO message_audio_summary_recipient (tenant_id, request_id, user_id, eligible)
                        VALUES ('tenant', 'request', ?, TRUE)
                        """, user);
                jdbc.update("""
                        INSERT INTO message_audio_summary_ready_notification
                            (tenant_id, delivery_id, request_id, user_id, generation_id, message_ref,
                             audio_ref, expires_at, created_at, attempts)
                        VALUES ('tenant', ?, 'request', ?, ?, 'message', ?,
                                TIMESTAMP '2099-01-01 00:00:00', ?, 4)
                        """, "delivery-" + user, user, generation, "audio-" + generation,
                        java.sql.Timestamp.valueOf(generation.equals("D") ? "2026-12-11 05:44:12" : "2026-12-11 05:44:13"));
            }
            var migration = new ResourceDatabasePopulator(new ClassPathResource("db/h2/add-audio-summary-ready-event.sql"));
            migration.execute(db);
            var events = jdbc.queryForList("SELECT * FROM message_audio_summary_ready_event ORDER BY generation_id");
            assertThat(events).hasSize(2);
            assertThat(events.get(0)).containsEntry("GENERATION_ID", "D").containsEntry("REVISION", 1L).containsEntry("STATE", "READY");
            assertThat(events.get(1)).containsEntry("GENERATION_ID", "S").containsEntry("REVISION", 1L);
            migration.execute(db);
            assertThat(jdbc.queryForList("SELECT * FROM message_audio_summary_ready_event ORDER BY generation_id")).isEqualTo(events);
            assertThat(jdbc.queryForList("SELECT attempts FROM message_audio_summary_ready_notification", Integer.class)).containsOnly(4);

            jdbc.execute("ALTER TABLE message_audio_summary_ready_event DROP CONSTRAINT IF EXISTS uq_audio_summary_ready_event_revision");
            // The old schema allowed any positive revision and required one revision per generation.
            jdbc.execute("ALTER TABLE message_audio_summary_ready_event DROP CONSTRAINT " +
                    jdbc.queryForObject("SELECT CONSTRAINT_NAME FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS " +
                            "WHERE TABLE_NAME = 'MESSAGE_AUDIO_SUMMARY_READY_EVENT' AND CONSTRAINT_TYPE = 'CHECK' " +
                            "AND CONSTRAINT_NAME IN (SELECT CONSTRAINT_NAME FROM INFORMATION_SCHEMA.CHECK_CONSTRAINTS " +
                            "WHERE CHECK_CLAUSE LIKE '%REVISION%')", String.class));
            jdbc.update("UPDATE message_audio_summary_ready_event SET revision = 2 WHERE generation_id = 'S'");
            jdbc.execute("ALTER TABLE message_audio_summary_ready_event ADD CONSTRAINT uq_audio_summary_ready_event_revision UNIQUE (tenant_id, request_id, revision)");
            jdbc.execute("CREATE TABLE message_audio_summary_ready_revision (tenant_id VARCHAR(100), request_id VARCHAR(100), revision BIGINT)");
            jdbc.update("INSERT INTO message_audio_summary_ready_revision VALUES ('tenant', 'request', 2)");
            migration.execute(db);
            assertThat(jdbc.queryForList("SELECT * FROM message_audio_summary_ready_event ORDER BY generation_id")).isEqualTo(events);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME = 'MESSAGE_AUDIO_SUMMARY_READY_REVISION'", Integer.class)).isZero();

            new ResourceDatabasePopulator(new ClassPathResource("db/h2/add-audio-summary-ready-terminal-failure.sql"))
                    .execute(db);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_ready_notification", Integer.class))
                    .isEqualTo(3);
            var repository = new JdbcAudioSummaryReadyNotificationRepository(JdbcClient.create(db), new DataSourceTransactionManager(db));
            // Historical attempts stay recorded, but only never-attempted notifications are dispatchable now.
            assertThat(repository.claim(10, Duration.ofSeconds(30))).isEmpty();
            assertThat(jdbc.queryForList("SELECT status FROM message_audio_summary_ready_notification", String.class))
                    .containsOnly("FAILED");
            jdbc.update("UPDATE message_audio_summary_ready_notification SET status = 'PENDING', attempts = 0");
            var claims = repository.claim(10, Duration.ofSeconds(30));
            assertThat(claims).hasSize(2);
            var defaultVoice = claims.stream().filter(c -> c.notification().audioRef().equals("audio-D")).toList();
            assertThat(defaultVoice).hasSize(1);
            assertThat(defaultVoice.get(0).notification().userIds()).containsExactly("user-d1", "user-d2");
            assertThat(jdbc.queryForList("SELECT delivery_id FROM message_audio_summary_ready_notification ORDER BY delivery_id", String.class))
                    .containsExactly("delivery-user-d1", "delivery-user-d2", "delivery-user-s");
            assertThat(claims).allSatisfy(c -> {
                assertThat(c.notification().deliveryId()).isEqualTo(c.notification().eventId());
                assertThat(c.notification().lifecycleId()).isEqualTo("request");
                assertThat(c.notification().revision()).isEqualTo(1);
                assertThat(c.notification().occurredAt()).isNotNull();
            });
            jdbc.update("UPDATE message_audio_summary_ready_notification SET status = 'FAILED'");
            assertThat(jdbc.queryForList("SELECT status FROM message_audio_summary_ready_notification", String.class))
                    .containsOnly("FAILED");
        } finally {
            db.shutdown();
        }
    }
}
