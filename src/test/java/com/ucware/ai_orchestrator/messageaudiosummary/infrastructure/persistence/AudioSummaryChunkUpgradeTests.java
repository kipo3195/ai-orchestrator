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

class AudioSummaryChunkUpgradeTests {
    @Test
    void legacyDataIsRetainedAndVersionedWithoutInventingScriptOrChunks() throws Exception {
        var db = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
        try {
            String current = new ClassPathResource("db/h2/schema.sql").getContentAsString(StandardCharsets.UTF_8);
            String legacy = current.substring(0, current.indexOf("-- One execution may"))
                    .replace("    audio_ref VARCHAR(200),\n", "")
                    .replace("    generation_finished BOOLEAN NOT NULL DEFAULT FALSE,\n", "")
                    .replace("    result_synchronized BOOLEAN NOT NULL DEFAULT FALSE,\n", "")
                    .replace("    contract_version INTEGER NOT NULL DEFAULT 2,\n", "")
                    .replace("    summary_id VARCHAR(36), -- legacy v1 only", "    summary_id VARCHAR(36) NOT NULL,");
            new ResourceDatabasePopulator(new ByteArrayResource(legacy.getBytes(StandardCharsets.UTF_8))).execute(db);
            var jdbc = new JdbcTemplate(db);
            jdbc.update("""
                    INSERT INTO message_audio_summary_generation
                        (tenant_id, generation_id, source_type, source_ref, voice_type, specification_version,
                         attempt, status, file_status, availability, file_ref)
                    VALUES ('tenant', 'old-generation', 'MESSAGE', 'message', 'D', 'v1', 1,
                            'COMPLETED', 'STORED', 'AVAILABLE', 'old-file')
                    """);
            jdbc.update("""
                    INSERT INTO message_audio_summary_execution
                        (tenant_id, execution_id, generation_id, summary_id, request_payload, status)
                    VALUES ('tenant', 'old-execution', 'old-generation', 'old-summary', 'unchanged-v1-input', 'SUCCEEDED')
                    """);
            new ResourceDatabasePopulator(new ClassPathResource("db/h2/add-audio-summary-chunks.sql")).execute(db);
            assertThat(jdbc.queryForMap("SELECT contract_version, request_payload FROM message_audio_summary_execution"))
                    .containsEntry("CONTRACT_VERSION", 1).containsEntry("REQUEST_PAYLOAD", "unchanged-v1-input");
            assertThat(jdbc.queryForMap("SELECT file_ref, audio_ref, generation_finished, result_synchronized FROM message_audio_summary_generation"))
                    .containsEntry("FILE_REF", "old-file").containsEntry("AUDIO_REF", null)
                    .containsEntry("GENERATION_FINISHED", false).containsEntry("RESULT_SYNCHRONIZED", false);
            for (String table : new String[]{"execution_audio", "ui_part", "audio_chunk"}) {
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_" + table, Integer.class)).isZero();
            }
            jdbc.update("""
                    INSERT INTO message_audio_summary_generation
                        (tenant_id, generation_id, source_type, source_ref, voice_type, specification_version, attempt, status, file_status)
                    VALUES ('tenant', 'new-generation', 'MESSAGE', 'message', 'D', 'v2', 1, 'RUNNING', 'PENDING')
                    """);
            jdbc.update("""
                    INSERT INTO message_audio_summary_execution
                        (tenant_id, execution_id, generation_id, contract_version, request_payload, status)
                    VALUES ('tenant', 'new-execution', 'new-generation', 2, 'v2-input', 'RUNNING')
                    """);
            jdbc.update("""
                    INSERT INTO message_audio_summary_execution_audio
                        (tenant_id, execution_id, generation_id, requested_voice_type)
                    VALUES ('tenant', 'new-execution', 'new-generation', 'D')
                    """);
            assertThat(jdbc.queryForObject("SELECT summary_id FROM message_audio_summary_execution WHERE contract_version=2", String.class)).isNull();
        } finally { db.shutdown(); }
    }
}
