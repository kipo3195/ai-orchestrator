package com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.persistence;

import java.util.Optional;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryDownloadQuery;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryExecutionResult.Chunk;

@Repository
public class JdbcAudioSummaryDownloadQuery implements AudioSummaryDownloadQuery {
    private final JdbcClient jdbc;
    private final ObjectMapper mapper;
    public JdbcAudioSummaryDownloadQuery(JdbcClient jdbc, ObjectMapper mapper) { this.jdbc = jdbc; this.mapper = mapper; }

    @Override
    public Optional<Snapshot> find(String tenantId, String userId, String audioRef, int chunkIndex) {
        // One statement gives a coherent count/state/chunk snapshot without holding a transaction over streaming.
        return jdbc.sql("""
                SELECT g.generation_id, g.omni_execution_id, g.status, g.voice_type, req.request_payload,
                    (SELECT COUNT(*) FROM message_audio_summary_ui_part p
                     WHERE p.tenant_id = g.tenant_id AND p.execution_id = g.omni_execution_id) AS total_chunks,
                    c.chunk_index, c.chunk_ref, c.format, c.duration_ms, c.size_bytes, c.expires_at
                FROM message_audio_summary_generation g
                LEFT JOIN message_audio_summary_audio_chunk c
                  ON c.tenant_id = g.tenant_id AND c.generation_id = g.generation_id AND c.chunk_index = :idx
                JOIN message_audio_summary_request_audio a
                  ON a.tenant_id = g.tenant_id AND a.generation_id = g.generation_id
                JOIN message_audio_summary_recipient r
                  ON r.tenant_id = a.tenant_id AND r.request_id = a.request_id
                JOIN message_audio_summary_request req
                  ON req.tenant_id = a.tenant_id AND req.request_id = a.request_id
                WHERE g.tenant_id = :tenant AND g.audio_ref = :audio AND g.specification_version = 'v2'
                  AND r.user_id = :user AND r.eligible = TRUE
                """).param("tenant", tenantId).param("user", userId).param("audio", audioRef).param("idx", chunkIndex)
                .query((rs, row) -> new AuthorizedSnapshot(rs.getString("request_payload"), rs.getString("voice_type"),
                        new Snapshot(rs.getString("generation_id"), rs.getString("omni_execution_id"),
                        rs.getInt("total_chunks"), "FAILED".equals(rs.getString("status")),
                        rs.getObject("chunk_index") == null ? null : new Chunk(rs.getInt("chunk_index"),
                                rs.getString("chunk_ref"), rs.getString("format"), rs.getLong("duration_ms"),
                                rs.getLong("size_bytes"), AudioSummaryReadyNotificationEnqueuer.instant(rs.getObject("expires_at"))))))
                .list().stream().filter(value -> authorized(value, userId)).map(AuthorizedSnapshot::snapshot).findFirst();
    }

    private boolean authorized(AuthorizedSnapshot value, String userId) {
        try {
            var request = mapper.readValue(value.payload(), LabelTriggeredAudioSummaryRequest.class);
            return request.recipients().stream()
                    .anyMatch(r -> r.userId().equals(userId) && r.voiceType().name().equals(value.voiceType()));
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Invalid stored audio summary request", exception);
        }
    }
    private record AuthorizedSnapshot(String payload, String voiceType, Snapshot snapshot) { }
}
