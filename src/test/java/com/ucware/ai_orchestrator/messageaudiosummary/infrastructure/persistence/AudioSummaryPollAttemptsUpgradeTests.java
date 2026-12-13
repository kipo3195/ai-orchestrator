package com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class AudioSummaryPollAttemptsUpgradeTests {
    @ParameterizedTest
    @ValueSource(strings = {"h2", "mariadb"})
    void existingExecutionStartsAtZeroWithoutChangingInputOrStatus(String dialect) throws Exception {
        // Both ALTER scripts run on H2; this does not verify native MariaDB behavior.
        var database = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
        try {
            String legacy = new ClassPathResource("db/h2/schema.sql").getContentAsString(StandardCharsets.UTF_8)
                    .replace("    poll_attempts INTEGER NOT NULL DEFAULT 0,\n", "");
            new ResourceDatabasePopulator(new ByteArrayResource(legacy.getBytes(StandardCharsets.UTF_8))).execute(database);
            var jdbc = new JdbcTemplate(database);
            jdbc.update("""
                    INSERT INTO message_audio_summary_generation
                        (tenant_id, generation_id, source_type, source_ref, voice_type,
                         specification_version, attempt, status, file_status)
                    VALUES ('tenant', 'generation', 'MESSAGE', 'message', 'D', 'v2', 1, 'RUNNING', 'CONVERTING')
                    """);
            jdbc.update("""
                    INSERT INTO message_audio_summary_execution
                        (tenant_id, execution_id, generation_id, request_payload, status)
                    VALUES ('tenant', 'execution', 'generation', 'immutable-input', 'RUNNING')
                    """);
            new ResourceDatabasePopulator(new ClassPathResource("db/" + dialect + "/add-audio-summary-poll-attempts.sql"))
                    .execute(database);
            assertThat(jdbc.queryForMap("SELECT request_payload, status, poll_attempts FROM message_audio_summary_execution"))
                    .containsEntry("REQUEST_PAYLOAD", "immutable-input")
                    .containsEntry("STATUS", "RUNNING").containsEntry("POLL_ATTEMPTS", 0);
        } finally {
            database.shutdown();
        }
    }
}
