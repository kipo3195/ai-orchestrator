package com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class AudioSummaryAvailabilityUpgradeTests {

    @ParameterizedTest
    @ValueSource(strings = {"h2", "mariadb"})
    void upgradesLegacyWholeFileRowsWithoutAssumingChunkAvailability(String dialect) {
        // Execute both upgrade scripts on H2; this does not verify a native MariaDB deployment.
        var database = new EmbeddedDatabaseBuilder().generateUniqueName(true)
                .setType(EmbeddedDatabaseType.H2).build();
        try {
            var jdbc = new JdbcTemplate(database);
            jdbc.execute("""
                    CREATE TABLE message_audio_summary_generation (
                        generation_id VARCHAR(36) PRIMARY KEY,
                        status VARCHAR(40) NOT NULL,
                        file_status VARCHAR(40) NOT NULL,
                        file_ref VARCHAR(1000),
                        valid_until TIMESTAMP WITH TIME ZONE
                    )
                    """);
            jdbc.update("""
                    INSERT INTO message_audio_summary_generation VALUES
                        ('ready', 'COMPLETED', 'STORED', 'file', TIMESTAMP WITH TIME ZONE '2099-01-01 00:00:00+00'),
                        ('expired', 'COMPLETED', 'STORED', 'file', TIMESTAMP WITH TIME ZONE '2000-01-01 00:00:00+00'),
                        ('missing', 'COMPLETED', 'STORED', ' ', TIMESTAMP WITH TIME ZONE '2099-01-01 00:00:00+00'),
                        ('failed', 'FAILED', 'FAILED', NULL, NULL),
                        ('running', 'RUNNING', 'CONVERTING', NULL, NULL),
                        ('queued', 'QUEUED', 'PENDING', NULL, NULL)
                    """);

            new ResourceDatabasePopulator(new ClassPathResource("db/" + dialect + "/add-audio-availability.sql"))
                    .execute(database);

            assertThat(jdbc.queryForMap("SELECT generation_id, availability FROM message_audio_summary_generation WHERE generation_id = 'ready'"))
                    .containsEntry("AVAILABILITY", "AVAILABLE");
            assertThat(jdbc.queryForList("""
                    SELECT availability FROM message_audio_summary_generation
                    WHERE generation_id IN ('expired', 'missing', 'failed')
                    """, String.class)).containsOnly("UNAVAILABLE");
            assertThat(jdbc.queryForList("""
                    SELECT availability FROM message_audio_summary_generation
                    WHERE generation_id IN ('running', 'queued')
                    """, String.class)).containsOnly("NOT_READY");
            jdbc.update("""
                    INSERT INTO message_audio_summary_generation (generation_id, status, file_status)
                    VALUES ('new', 'QUEUED', 'PENDING')
                    """);
            assertThat(jdbc.queryForObject("SELECT availability FROM message_audio_summary_generation WHERE generation_id = 'new'",
                    String.class)).isEqualTo("NOT_READY");
        } finally {
            database.shutdown();
        }
    }
}
