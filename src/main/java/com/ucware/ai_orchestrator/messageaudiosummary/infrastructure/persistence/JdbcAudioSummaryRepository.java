package com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.persistence;

import static com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryRequestException.Reason.*;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryRequestException;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryRepository;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryLifecycle;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryLifecycle.RecipientAssessment;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryVoiceType;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest;

@Repository
public class JdbcAudioSummaryRepository implements AudioSummaryRepository {

    private final JdbcClient jdbc;
    private final TransactionTemplate transactions;
    private final ObjectMapper objectMapper;

    public JdbcAudioSummaryRepository(JdbcClient jdbc, PlatformTransactionManager transactionManager,
            ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
        this.objectMapper = objectMapper;
    }

    @Override
    public Instant currentTime() {
        try {
            return jdbc.sql("SELECT CURRENT_TIMESTAMP")
                    .query((rs, row) -> instant(rs.getObject(1))).single();
        } catch (DataAccessException exception) {
            throw new AudioSummaryRequestException(PERSISTENCE_UNAVAILABLE, exception);
        }
    }

    @Override
    public CreationResult create(LabelTriggeredAudioSummaryRequest request,
            AudioSummaryVoiceType requiredVoiceType, List<RecipientAssessment> recipients) {
        // A conflicting unique insert may be a concurrent request's committed creation.
        // Resolve again in a fresh transaction so a failed insert is never reused.
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                return transactions.execute(status -> createInTransaction(request, requiredVoiceType, recipients));
            } catch (DuplicateKeyException exception) {
                if (attempt == 1) {
                    throw new AudioSummaryRequestException(PERSISTENCE_UNAVAILABLE, exception);
                }
            } catch (DataAccessException exception) {
                throw new AudioSummaryRequestException(PERSISTENCE_UNAVAILABLE, exception);
            }
        }
        throw new AudioSummaryRequestException(PERSISTENCE_UNAVAILABLE);
    }

    private CreationResult createInTransaction(LabelTriggeredAudioSummaryRequest request,
            AudioSummaryVoiceType requiredVoiceType, List<RecipientAssessment> recipients) {
        List<Identity> identities = jdbc.sql("""
                        SELECT canonical_request_id, request_payload
                        FROM message_audio_summary_identity
                        WHERE tenant_id = :tenantId AND (request_id = :requestId OR trigger_id = :triggerId)
                        """)
                .param("tenantId", request.tenantId()).param("requestId", request.requestId())
                .param("triggerId", request.triggerId())
                .query((rs, row) -> new Identity(rs.getString("canonical_request_id"),
                        readRequest(rs.getString("request_payload")))).list();
        if (!identities.isEmpty()) {
            if (identities.size() != 1 || !identities.get(0).request().equals(request)) {
                throw new AudioSummaryRequestException(CONTRACT_CONFLICT);
            }
            return new CreationResult(false, load(request.tenantId(), identities.get(0).canonicalRequestId()));
        }

        Optional<String> existingId = jdbc.sql("""
                        SELECT request_id FROM message_audio_summary_request
                        WHERE tenant_id = :tenantId AND source_type = :sourceType
                          AND source_ref = :sourceRef AND trigger_type = :triggerType
                        """)
                .param("tenantId", request.tenantId()).param("sourceType", request.sourceRef().type())
                .param("sourceRef", request.sourceRef().ref()).param("triggerType", request.triggerType())
                .query(String.class).optional();
        if (existingId.isPresent()) {
            AudioSummaryLifecycle existing = load(request.tenantId(), existingId.get());
            if (!existing.request().sameSourceSnapshot(request)) {
                throw new AudioSummaryRequestException(CONTRACT_CONFLICT);
            }
            insertIdentity(request, existingId.get());
            return new CreationResult(false, existing);
        }

        jdbc.sql("""
                        INSERT INTO message_audio_summary_request (
                            tenant_id, request_id, trigger_id, source_type, source_ref, trigger_type,
                            delivery_mode, request_payload, required_voice_type, status, created_at
                        ) VALUES (
                            :tenantId, :requestId, :triggerId, :sourceType, :sourceRef, :triggerType,
                            'RECIPIENT_PUSH', :payload, :requiredVoiceType, 'DETECTED', CURRENT_TIMESTAMP
                        )
                        """)
                .param("tenantId", request.tenantId()).param("requestId", request.requestId())
                .param("triggerId", request.triggerId()).param("sourceType", request.sourceRef().type())
                .param("sourceRef", request.sourceRef().ref()).param("triggerType", request.triggerType())
                .param("payload", writeRequest(request)).param("requiredVoiceType", requiredVoiceType.name())
                .update();
        for (RecipientAssessment recipient : recipients) {
            jdbc.sql("""
                            INSERT INTO message_audio_summary_recipient (
                                tenant_id, request_id, user_id, eligible, reason
                            ) VALUES (:tenantId, :requestId, :userId, :eligible, :reason)
                            """)
                    .param("tenantId", request.tenantId()).param("requestId", request.requestId())
                    .param("userId", recipient.userId()).param("eligible", recipient.eligible())
                    .param("reason", recipient.reason()).update();
        }
        insertIdentity(request, request.requestId());
        return new CreationResult(true, load(request.tenantId(), request.requestId()));
    }

    private void insertIdentity(LabelTriggeredAudioSummaryRequest request, String canonicalRequestId) {
        jdbc.sql("""
                        INSERT INTO message_audio_summary_identity (
                            tenant_id, request_id, trigger_id, canonical_request_id, request_payload
                        ) VALUES (:tenantId, :requestId, :triggerId, :canonicalRequestId, :payload)
                        """)
                .param("tenantId", request.tenantId()).param("requestId", request.requestId())
                .param("triggerId", request.triggerId()).param("canonicalRequestId", canonicalRequestId)
                .param("payload", writeRequest(request)).update();
    }

    private AudioSummaryLifecycle load(String tenantId, String requestId) {
        StoredRequest stored = jdbc.sql("""
                        SELECT request_payload, required_voice_type, status, created_at
                        FROM message_audio_summary_request
                        WHERE tenant_id = :tenantId AND request_id = :requestId
                        """)
                .param("tenantId", tenantId).param("requestId", requestId)
                .query(this::mapRequest).single();
        List<RecipientAssessment> recipients = jdbc.sql("""
                        SELECT user_id, eligible, reason FROM message_audio_summary_recipient
                        WHERE tenant_id = :tenantId AND request_id = :requestId ORDER BY user_id
                        """)
                .param("tenantId", tenantId).param("requestId", requestId)
                .query((rs, row) -> new RecipientAssessment(rs.getString("user_id"),
                        rs.getBoolean("eligible"), rs.getString("reason"))).list();
        return new AudioSummaryLifecycle(stored.request(), stored.status(), stored.requiredVoiceType(),
                recipients, stored.createdAt());
    }

    private StoredRequest mapRequest(ResultSet rs, int row) throws SQLException {
        return new StoredRequest(readRequest(rs.getString("request_payload")),
                AudioSummaryLifecycle.Status.valueOf(rs.getString("status")),
                AudioSummaryVoiceType.valueOf(rs.getString("required_voice_type")),
                instant(rs.getObject("created_at")));
    }

    private String writeRequest(LabelTriggeredAudioSummaryRequest request) {
        try {
            return objectMapper.writeValueAsString(request);
        } catch (JsonProcessingException exception) {
            throw new AudioSummaryRequestException(PERSISTENCE_UNAVAILABLE, exception);
        }
    }

    private LabelTriggeredAudioSummaryRequest readRequest(String value) {
        try {
            return objectMapper.readValue(value, LabelTriggeredAudioSummaryRequest.class);
        } catch (JsonProcessingException exception) {
            throw new AudioSummaryRequestException(PERSISTENCE_UNAVAILABLE, exception);
        }
    }

    private static Instant instant(Object value) throws SQLException {
        if (value instanceof Instant instant) {
            return instant;
        }
        if (value instanceof OffsetDateTime offset) {
            return offset.toInstant();
        }
        if (value instanceof Timestamp timestamp) {
            return timestamp.toInstant();
        }
        throw new SQLException("Unsupported timestamp type");
    }

    private record Identity(String canonicalRequestId, LabelTriggeredAudioSummaryRequest request) {
    }

    private record StoredRequest(LabelTriggeredAudioSummaryRequest request, AudioSummaryLifecycle.Status status,
            AudioSummaryVoiceType requiredVoiceType, Instant createdAt) {
    }
}
