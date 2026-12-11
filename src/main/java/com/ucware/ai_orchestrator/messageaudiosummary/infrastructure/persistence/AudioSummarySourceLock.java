package com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.persistence;

import org.springframework.jdbc.core.simple.JdbcClient;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest.SourceRef;

/** Transaction-scoped source lock, shared by acceptance and execution preparation. */
final class AudioSummarySourceLock {
    private AudioSummarySourceLock() { }

    static void lock(JdbcClient jdbc, String tenantId, SourceRef source) {
        var existing = jdbc.sql("""
                SELECT source_ref FROM message_audio_summary_source_lock
                WHERE tenant_id = :tenant AND source_type = :type AND source_ref = :ref FOR UPDATE
                """).param("tenant", tenantId).param("type", source.type()).param("ref", source.ref())
                .query(String.class).optional();
        if (existing.isEmpty()) {
            // Concurrent first inserts may conflict. Acceptance retries in a fresh transaction.
            jdbc.sql("""
                    INSERT INTO message_audio_summary_source_lock (tenant_id, source_type, source_ref)
                    VALUES (:tenant, :type, :ref)
                    """).param("tenant", tenantId).param("type", source.type()).param("ref", source.ref()).update();
        }
    }
}
