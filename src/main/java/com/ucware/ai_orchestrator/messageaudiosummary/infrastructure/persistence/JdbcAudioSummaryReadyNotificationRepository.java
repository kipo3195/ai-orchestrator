package com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.persistence;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryReadyNotificationGateway.Notification;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryReadyNotificationRepository;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryVoiceType;

@Repository
public class JdbcAudioSummaryReadyNotificationRepository implements AudioSummaryReadyNotificationRepository {
    private final JdbcClient jdbc;
    private final TransactionTemplate transactions;

    public JdbcAudioSummaryReadyNotificationRepository(JdbcClient jdbc, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    @Override
    public List<Claim> claim(int limit, Duration lease) {
        return transactions.execute(transaction -> {
            jdbc.sql("""
                    UPDATE message_audio_summary_ready_notification SET status = 'EXPIRED', claim_token = NULL
                    WHERE status = 'PENDING' AND expires_at <= CURRENT_TIMESTAMP
                    """).update();
            // A claimed notification may have outlived its worker. Never send it a second time.
            jdbc.sql("""
                    UPDATE message_audio_summary_ready_notification SET status = 'FAILED', claim_token = NULL
                    WHERE status = 'PENDING' AND attempts > 0 AND next_attempt_at <= CURRENT_TIMESTAMP
                    """).update();
            var groups = jdbc.sql("""
                    SELECT e.tenant_id, e.request_id, e.generation_id, e.event_id, e.revision, e.state, e.occurred_at,
                           r.send_id, r.send_name, g.voice_type
                    FROM message_audio_summary_ready_event e
                    JOIN message_audio_summary_request r ON r.tenant_id = e.tenant_id AND r.request_id = e.request_id
                    JOIN message_audio_summary_generation g ON g.tenant_id = e.tenant_id AND g.generation_id = e.generation_id
                    WHERE g.status IN ('RUNNING', 'COMPLETED')
                      AND EXISTS (SELECT 1 FROM message_audio_summary_request_audio a
                          WHERE a.tenant_id = e.tenant_id AND a.request_id = e.request_id AND a.generation_id = e.generation_id)
                      AND EXISTS (
                          SELECT 1 FROM message_audio_summary_ready_notification n
                          JOIN message_audio_summary_recipient recipient
                            ON recipient.tenant_id = n.tenant_id AND recipient.request_id = n.request_id AND recipient.user_id = n.user_id
                          WHERE n.tenant_id = e.tenant_id AND n.request_id = e.request_id AND n.generation_id = e.generation_id
                            AND n.status = 'PENDING' AND n.attempts = 0
                            AND n.expires_at > CURRENT_TIMESTAMP AND recipient.eligible = TRUE)
                      AND NOT EXISTS (
                          SELECT 1 FROM message_audio_summary_ready_notification n
                          JOIN message_audio_summary_recipient recipient
                            ON recipient.tenant_id = n.tenant_id AND recipient.request_id = n.request_id AND recipient.user_id = n.user_id
                          WHERE n.tenant_id = e.tenant_id AND n.request_id = e.request_id AND n.generation_id = e.generation_id
                            AND n.status = 'PENDING' AND n.expires_at > CURRENT_TIMESTAMP AND recipient.eligible = TRUE
                            AND n.next_attempt_at > CURRENT_TIMESTAMP)
                    ORDER BY e.occurred_at, e.event_id LIMIT :limit
                    """).param("limit", limit).query((rs, row) -> new Group(rs.getString(1), rs.getString(2), rs.getString(3),
                            rs.getString(4), rs.getLong(5), rs.getString(6), instant(rs.getObject(7)), rs.getString(8),
                            rs.getString(9), AudioSummaryVoiceType.valueOf(rs.getString(10)))).list();
            List<Claim> claimed = new ArrayList<>();
            for (var group : groups) {
                // Serialize claims for the entire request/generation group, including on multiple workers.
                jdbc.sql("""
                        SELECT event_id FROM message_audio_summary_ready_event
                        WHERE tenant_id = :tenant AND request_id = :request AND generation_id = :generation FOR UPDATE
                        """).param("tenant", group.tenantId()).param("request", group.requestId())
                        .param("generation", group.generationId()).query(String.class).single();
                var members = jdbc.sql("""
                        SELECT n.user_id, n.delivery_id, n.message_ref, n.audio_ref, n.expires_at, n.next_attempt_at
                        FROM message_audio_summary_ready_notification n
                        JOIN message_audio_summary_recipient r
                          ON r.tenant_id = n.tenant_id AND r.request_id = n.request_id AND r.user_id = n.user_id
                        WHERE n.tenant_id = :tenant AND n.request_id = :request AND n.generation_id = :generation
                          AND n.status = 'PENDING' AND n.attempts = 0
                          AND n.expires_at > CURRENT_TIMESTAMP AND r.eligible = TRUE
                        ORDER BY n.user_id FOR UPDATE
                        """).param("tenant", group.tenantId()).param("request", group.requestId())
                        .param("generation", group.generationId()).query((rs, row) -> new Member(rs.getString(1), rs.getString(2),
                                rs.getString(3), rs.getString(4), instant(rs.getObject(5)), instant(rs.getObject(6)))).list();
                Instant now = jdbc.sql("SELECT CURRENT_TIMESTAMP").query((rs, row) -> instant(rs.getObject(1))).single();
                if (members.isEmpty() || members.stream().anyMatch(m -> m.nextAttemptAt().isAfter(now))) { continue; }
                String token = UUID.randomUUID().toString();
                for (var member : members) {
                    jdbc.sql("""
                            UPDATE message_audio_summary_ready_notification
                            SET claim_token = :token, next_attempt_at = :next, attempts = attempts + 1
                            WHERE tenant_id = :tenant AND delivery_id = :delivery
                            """).param("token", token).param("next", Timestamp.from(now.plus(lease)))
                            .param("tenant", group.tenantId()).param("delivery", member.deliveryId()).update();
                }
                var first = members.get(0);
                var expiry = members.stream().map(Member::expiresAt).min(Instant::compareTo).orElseThrow();
                // Event IDs already identify exactly one persisted request/generation group.
                var notification = new Notification(group.tenantId(), members.stream().map(Member::userId).toList(),
                        group.voiceType(), group.eventId(), first.messageRef(), first.audioRef(), expiry,
                        group.sendId(), group.sendName(), group.requestId(), group.eventId(), group.revision(),
                        group.state(), group.occurredAt());
                claimed.add(new Claim(notification, token));
            }
            return claimed;
        });
    }

    @Override
    public void accepted(Claim claim) {
        jdbc.sql("""
                UPDATE message_audio_summary_ready_notification
                SET status = 'ACCEPTED', accepted_at = CURRENT_TIMESTAMP, claim_token = NULL
                WHERE tenant_id = :tenant AND claim_token = :token AND status = 'PENDING'
                """).param("tenant", claim.notification().tenantId()).param("token", claim.token()).update();
    }

    @Override
    public void failed(Claim claim) {
        jdbc.sql("""
                UPDATE message_audio_summary_ready_notification SET status = 'FAILED', claim_token = NULL
                WHERE tenant_id = :tenant AND claim_token = :token AND status = 'PENDING'
                """).param("tenant", claim.notification().tenantId()).param("token", claim.token()).update();
    }

    private static Instant instant(Object value) { return AudioSummaryReadyNotificationEnqueuer.instant(value); }
    private record Group(String tenantId, String requestId, String generationId, String eventId, long revision,
            String state, Instant occurredAt, String sendId, String sendName, AudioSummaryVoiceType voiceType) { }
    private record Member(String userId, String deliveryId, String messageRef, String audioRef, Instant expiresAt,
            Instant nextAttemptAt) { }
}
