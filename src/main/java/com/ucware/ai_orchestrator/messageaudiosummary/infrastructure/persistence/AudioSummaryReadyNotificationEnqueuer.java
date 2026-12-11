package com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.persistence;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest;

/** Called inside the transaction holding the generation lock; never performs network I/O. */
final class AudioSummaryReadyNotificationEnqueuer {
    private AudioSummaryReadyNotificationEnqueuer() { }

    static void enqueue(JdbcClient jdbc, ObjectMapper mapper, String tenantId, String generationId) {
        var ready = jdbc.sql("""
                SELECT g.audio_ref, g.source_ref, g.voice_type, c.expires_at
                FROM message_audio_summary_generation g
                JOIN message_audio_summary_audio_chunk c
                  ON c.tenant_id = g.tenant_id AND c.generation_id = g.generation_id AND c.chunk_index = 0
                WHERE g.tenant_id = :tenant AND g.generation_id = :generation
                  AND g.specification_version = 'v2' AND g.audio_ref IS NOT NULL
                  AND g.status IN ('RUNNING', 'COMPLETED') AND c.expires_at > CURRENT_TIMESTAMP
                  AND EXISTS (SELECT 1 FROM message_audio_summary_ui_part p
                      WHERE p.tenant_id = g.tenant_id AND p.execution_id = g.omni_execution_id AND p.chunk_index = 0)
                """).param("tenant", tenantId).param("generation", generationId)
                .query((rs, row) -> new Ready(rs.getString(1), rs.getString(2), rs.getString(3), instant(rs.getObject(4))))
                .optional();
        if (ready.isEmpty()) { return; }
        var value = ready.get();
        var requests = jdbc.sql("""
                SELECT r.request_id, r.request_payload FROM message_audio_summary_request r
                JOIN message_audio_summary_request_audio a ON a.tenant_id = r.tenant_id AND a.request_id = r.request_id
                WHERE a.tenant_id = :tenant AND a.generation_id = :generation ORDER BY r.request_id
                """).param("tenant", tenantId).param("generation", generationId)
                .query((rs, row) -> new Request(rs.getString(1), rs.getString(2))).list();
        for (var request : requests) {
            LabelTriggeredAudioSummaryRequest payload;
            try { payload = mapper.readValue(request.payload(), LabelTriggeredAudioSummaryRequest.class); }
            catch (JsonProcessingException exception) { throw new IllegalStateException("Invalid stored audio summary request", exception); }
            boolean eventPrepared = false;
            for (var recipient : payload.recipients()) {
                if (!recipient.voiceType().name().equals(value.voiceType())) { continue; }
                var eligible = jdbc.sql("""
                        SELECT COUNT(*) FROM message_audio_summary_recipient
                        WHERE tenant_id = :tenant AND request_id = :request AND user_id = :user AND eligible = TRUE
                        """).param("tenant", tenantId).param("request", request.id()).param("user", recipient.userId())
                        .query(Integer.class).single();
                if (eligible == 0) { continue; }
                if (!eventPrepared) {
                    prepareEvent(jdbc, tenantId, request.id(), generationId);
                    eventPrepared = true;
                }
                jdbc.sql("""
                        INSERT INTO message_audio_summary_ready_notification
                            (tenant_id, delivery_id, request_id, user_id, generation_id, message_ref, audio_ref, expires_at)
                        SELECT :tenant, :delivery, :request, :user, :generation, :message, :audio, :expires
                        WHERE NOT EXISTS (SELECT 1 FROM message_audio_summary_ready_notification
                            WHERE tenant_id = :tenant AND request_id = :request AND user_id = :user AND generation_id = :generation)
                        """).param("tenant", tenantId).param("delivery", UUID.randomUUID().toString())
                        .param("request", request.id()).param("user", recipient.userId()).param("generation", generationId)
                        .param("message", value.messageRef()).param("audio", value.audioRef())
                        .param("expires", Timestamp.from(value.expiresAt())).update();
            }
        }
    }

    private static void prepareEvent(JdbcClient jdbc, String tenantId, String requestId, String generationId) {
        int existing = jdbc.sql("""
                SELECT COUNT(*) FROM message_audio_summary_ready_event
                WHERE tenant_id = :tenant AND request_id = :request AND generation_id = :generation
                """).param("tenant", tenantId).param("request", requestId).param("generation", generationId)
                .query(Integer.class).single();
        if (existing != 0) { return; }
        jdbc.sql("""
                INSERT INTO message_audio_summary_ready_event
                    (tenant_id, request_id, generation_id, event_id, revision, state, occurred_at)
                VALUES (:tenant, :request, :generation, :event, 1, 'READY', CURRENT_TIMESTAMP)
                """).param("tenant", tenantId).param("request", requestId).param("generation", generationId)
                .param("event", UUID.randomUUID().toString()).update();
    }

    static Instant instant(Object value) {
        if (value instanceof OffsetDateTime offset) { return offset.toInstant(); }
        if (value instanceof Timestamp timestamp) { return timestamp.toInstant(); }
        return (Instant) value;
    }

    private record Ready(String audioRef, String messageRef, String voiceType, Instant expiresAt) { }
    private record Request(String id, String payload) { }
}
