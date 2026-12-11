package com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.persistence;

import java.sql.Timestamp;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryReadyNotificationGateway.Notification;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryReadyNotificationRepository;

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
            var notifications = jdbc.sql("""
                    SELECT n.tenant_id, n.user_id, n.delivery_id, n.message_ref, n.audio_ref, n.expires_at, r.send_id, r.send_name, n.request_id,
                           e.event_id, e.revision, e.state, e.occurred_at
                    FROM message_audio_summary_ready_notification n
                    JOIN message_audio_summary_ready_event e
                      ON e.tenant_id = n.tenant_id AND e.request_id = n.request_id AND e.generation_id = n.generation_id
                    JOIN message_audio_summary_request r ON r.tenant_id = n.tenant_id AND r.request_id = n.request_id
                    JOIN message_audio_summary_generation g ON g.tenant_id = n.tenant_id AND g.generation_id = n.generation_id
                    WHERE n.status = 'PENDING' AND n.next_attempt_at <= CURRENT_TIMESTAMP AND n.expires_at > CURRENT_TIMESTAMP
                      AND g.status IN ('RUNNING', 'COMPLETED')
                      AND EXISTS (SELECT 1 FROM message_audio_summary_request_audio a
                          WHERE a.tenant_id = n.tenant_id AND a.request_id = n.request_id AND a.generation_id = n.generation_id)
                      AND EXISTS (SELECT 1 FROM message_audio_summary_recipient r
                          WHERE r.tenant_id = n.tenant_id AND r.request_id = n.request_id AND r.user_id = n.user_id AND r.eligible = TRUE)
                    ORDER BY n.next_attempt_at, n.delivery_id LIMIT :limit
                    """).param("limit", limit).query((rs, row) -> new Notification(rs.getString(1), rs.getString(2),
                            rs.getString(3), rs.getString(4), rs.getString(5), AudioSummaryReadyNotificationEnqueuer.instant(rs.getObject(6)),
                            rs.getString(7), rs.getString(8), rs.getString(9), rs.getString(10), rs.getLong(11),
                            rs.getString(12), AudioSummaryReadyNotificationEnqueuer.instant(rs.getObject(13)))).list();
            var now = jdbc.sql("SELECT CURRENT_TIMESTAMP").query((rs, row) -> AudioSummaryReadyNotificationEnqueuer.instant(rs.getObject(1))).single();
            List<Claim> claimed = new ArrayList<>();
            for (var notification : notifications) {
                String token = UUID.randomUUID().toString();
                int updated = jdbc.sql("""
                        UPDATE message_audio_summary_ready_notification
                        SET claim_token = :token, next_attempt_at = :next, attempts = attempts + 1
                        WHERE tenant_id = :tenant AND delivery_id = :delivery AND status = 'PENDING'
                          AND next_attempt_at <= CURRENT_TIMESTAMP AND expires_at > CURRENT_TIMESTAMP
                        """).param("token", token).param("next", Timestamp.from(now.plus(lease)))
                        .param("tenant", notification.tenantId()).param("delivery", notification.deliveryId()).update();
                if (updated == 1) { claimed.add(new Claim(notification, token)); }
            }
            return claimed;
        });
    }

    @Override
    public void accepted(Claim claim) {
        jdbc.sql("""
                UPDATE message_audio_summary_ready_notification
                SET status = 'ACCEPTED', accepted_at = CURRENT_TIMESTAMP, claim_token = NULL
                WHERE tenant_id = :tenant AND delivery_id = :delivery AND claim_token = :token AND status = 'PENDING'
                """).param("tenant", claim.notification().tenantId()).param("delivery", claim.notification().deliveryId())
                .param("token", claim.token()).update();
    }

    @Override
    public void retry(Claim claim, Duration delay) {
        var now = jdbc.sql("SELECT CURRENT_TIMESTAMP").query((rs, row) -> AudioSummaryReadyNotificationEnqueuer.instant(rs.getObject(1))).single();
        jdbc.sql("""
                UPDATE message_audio_summary_ready_notification SET next_attempt_at = :next, claim_token = NULL
                WHERE tenant_id = :tenant AND delivery_id = :delivery AND claim_token = :token AND status = 'PENDING'
                """).param("next", Timestamp.from(now.plus(delay)))
                .param("tenant", claim.notification().tenantId()).param("delivery", claim.notification().deliveryId())
                .param("token", claim.token()).update();
    }
}
