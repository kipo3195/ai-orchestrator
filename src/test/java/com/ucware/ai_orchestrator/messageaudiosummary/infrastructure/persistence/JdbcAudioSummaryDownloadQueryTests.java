package com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.persistence;

import static org.assertj.core.api.Assertions.*;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryLifecycle.RecipientAssessment;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryVoiceType;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest.Recipient;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest.SourceRef;

@JdbcTest
@ActiveProfiles("test")
@Import({JdbcAudioSummaryDownloadQuery.class, JdbcAudioSummaryRepository.class, JdbcAudioSummaryDownloadQueryTests.Config.class})
class JdbcAudioSummaryDownloadQueryTests {
    @TestConfiguration(proxyBeanMethods = false) static class Config {
        @Bean ObjectMapper objectMapper() { return new ObjectMapper().findAndRegisterModules(); }
    }
    @Autowired JdbcAudioSummaryRepository repository;
    @Autowired JdbcAudioSummaryDownloadQuery query;
    @Autowired JdbcTemplate jdbc;

    private void seed(Instant expiresAt) {
        var request = new LabelTriggeredAudioSummaryRequest("req", "trigger", "t", "LABEL_MATCHED",
                new SourceRef("MESSAGE", "message"), List.of(
                        new Recipient("d-user", AudioSummaryVoiceType.D, List.of("label"), List.of("label")),
                        new Recipient("s-user", AudioSummaryVoiceType.S, List.of("label"), List.of("label")),
                        new Recipient("denied", AudioSummaryVoiceType.D, List.of("label"), List.of("label"))),
                expiresAt.minusSeconds(3600), expiresAt, AudioSummaryVoiceType.A);
        var created = repository.create(request, AudioSummaryVoiceType.A, List.of(
                new RecipientAssessment("d-user", true, null), new RecipientAssessment("s-user", true, null),
                new RecipientAssessment("denied", false, "POLICY")));
        var generation = created.generations().stream().filter(g -> g.generation().voiceType() == AudioSummaryVoiceType.D)
                .findFirst().orElseThrow().generation();
        jdbc.update("UPDATE message_audio_summary_generation SET audio_ref = 'audio', omni_execution_id = 'exec' WHERE generation_id = ?",
                generation.generationId());
        jdbc.update("""
                INSERT INTO message_audio_summary_execution
                (tenant_id, execution_id, generation_id, request_payload, status)
                VALUES ('t', 'exec', ?, '{}', 'RUNNING')
                """, generation.generationId());
    }
    private void script() {
        for (int i = 0; i < 5; i++) {
            jdbc.update("INSERT INTO message_audio_summary_ui_part (tenant_id, execution_id, chunk_index, ui_text) VALUES ('t','exec',?,'text')", i);
        }
    }
    @Test void totalComesFromScriptAndIndividualChunkIsQueriedRegardlessOfAvailabilityCache() {
        seed(Instant.now().plusSeconds(3600)); script();
        var id = query.find("t", "d-user", "audio", 0).orElseThrow().generationId();
        jdbc.update("""
                INSERT INTO message_audio_summary_audio_chunk
                (tenant_id,generation_id,chunk_index,chunk_ref,format,duration_ms,size_bytes,expires_at)
                VALUES ('t',?,0,'file','wav',123,12,CURRENT_TIMESTAMP + INTERVAL '1' HOUR)
                """, id);
        var first = query.find("t", "d-user", "audio", 0).orElseThrow();
        assertThat(first.totalChunks()).isEqualTo(5);
        assertThat(first.chunk().chunkRef()).isEqualTo("file");
        assertThat(first.chunk().sizeBytes()).isEqualTo(12);
        assertThat(query.find("t", "d-user", "audio", 1).orElseThrow().chunk()).isNull();
    }
    @Test void scriptNotReadyCanBeDistinguishedFromUnknownAudio() {
        seed(Instant.now().plusSeconds(3600));
        assertThat(query.find("t", "d-user", "audio", 0).orElseThrow().totalChunks()).isZero();
        assertThat(query.find("t", "d-user", "missing", 0)).isEmpty();
    }
    @Test void tenantUserEligibilityAndRequestedVoiceRestrictAccess() {
        seed(Instant.now().plusSeconds(3600));
        assertThat(query.find("other", "d-user", "audio", 0)).isEmpty();
        assertThat(query.find("t", "other", "audio", 0)).isEmpty();
        assertThat(query.find("t", "denied", "audio", 0)).isEmpty();
        assertThat(query.find("t", "s-user", "audio", 0)).isEmpty();
    }
    @Test void triggerExpiryDoesNotOverrideSeparateAudioChunkLifetime() {
        seed(Instant.now().minusSeconds(60));
        assertThat(query.find("t", "d-user", "audio", 0)).isPresent();
    }
    @Test void failureIsReturnedEvenWhenChunksAreNotYetReady() {
        seed(Instant.now().plusSeconds(3600)); script();
        jdbc.update("UPDATE message_audio_summary_generation SET status = 'FAILED' WHERE audio_ref = 'audio'");
        assertThat(query.find("t", "d-user", "audio", 0).orElseThrow().failed()).isTrue();
    }
}
