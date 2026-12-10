package com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.persistence;

import static com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryRequestException.Reason.*;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryRequestException;
import com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryWorkAvailable;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryRepository;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryGeneration;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryLifecycle;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryLifecycle.RecipientAssessment;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryVoiceType;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest;

@Repository
public class JdbcAudioSummaryRepository implements AudioSummaryRepository {

    private final JdbcClient jdbc;
    private final TransactionTemplate transactions;
    private final ObjectMapper objectMapper;
    private final ApplicationEventPublisher events;

    public JdbcAudioSummaryRepository(JdbcClient jdbc, PlatformTransactionManager transactionManager,
            ObjectMapper objectMapper, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
        this.objectMapper = objectMapper;
        this.events = events;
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
                // 콜백이 정상적으로 종료되었을 때 Spring이 자동으로 커밋을 수행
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

        // 기존 식별자가 있으면 요청 내용이 동일한지 검증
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
            return resolveGenerations(false, request.tenantId(), identities.get(0).canonicalRequestId());
        }

        // 같은 쪽지가 다른 requestId/triggerId로 다시 들어왔는지 확인
        // 기존 접수가 있으면 수신자·라벨·음성 유형이 같은지 검증하고 식별자를 추가로 연결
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
            return resolveGenerations(false, request.tenantId(), existingId.get());
        }

        // 신규 저장 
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
        return resolveGenerations(true, request.tenantId(), request.requestId());
    }

    private CreationResult resolveGenerations(boolean created, String tenantId, String requestId) {
        // LABEL_MATCHED has one canonical request per source. Lock it even on retransmission:
        // lookup, attempt allocation and request linkage must be serialized for that source.
        jdbc.sql("""
                        SELECT request_id FROM message_audio_summary_request
                        WHERE tenant_id = :tenantId AND request_id = :requestId FOR UPDATE
                        """)
                .param("tenantId", tenantId).param("requestId", requestId).query(String.class).single();
        AudioSummaryLifecycle lifecycle = load(tenantId, requestId);
        Instant now = currentTime();

        List<AudioSummaryVoiceType> types = lifecycle.requiredVoiceType() == AudioSummaryVoiceType.A
                ? List.of(AudioSummaryVoiceType.D, AudioSummaryVoiceType.S)
                : List.of(lifecycle.requiredVoiceType());

        List<GenerationResolution> resolutions = new ArrayList<>();
        for (AudioSummaryVoiceType type : types) {
            var source = lifecycle.request().sourceRef();
            Optional<AudioSummaryGeneration> latest = findLatestGeneration(tenantId, source, type);
            AudioSummaryGeneration generation;
            Resolution resolution;
            if (latest.isPresent() && latest.get().reusableAt(now)) {
                generation = latest.get();
                resolution = Resolution.REUSED;
            } else if (latest.isPresent() && latest.get().inProgress()) {
                generation = latest.get();
                resolution = Resolution.WAITING;
            } else {
                generation = new AudioSummaryGeneration(UUID.randomUUID().toString(), type,
                        AudioSummaryGeneration.SPECIFICATION_VERSION, latest.map(g -> g.attempt() + 1).orElse(1),
                        AudioSummaryGeneration.Status.QUEUED, AudioSummaryGeneration.FileStatus.PENDING,
                        AudioSummaryGeneration.Availability.NOT_READY, null, null, null);
                insertGeneration(tenantId, source, generation);
                resolution = Resolution.CREATED;
            }
            linkGeneration(tenantId, requestId, generation);
            resolutions.add(new GenerationResolution(generation, resolution));
        }
        if (resolutions.stream().anyMatch(value -> value.generation().status() == AudioSummaryGeneration.Status.QUEUED)) {
            // 이벤트 발행
            // 전달한 객체의 타입과 호환되는 파라미터를 가진 @TransactionalEventListener 메서드를 Spring이 찾아 처리
            // AudioSummaryAfterCommitDispatcher의 onWorkAvailable
            events.publishEvent(new AudioSummaryWorkAvailable(tenantId, lifecycle.request().sourceRef()));
        }
        return new CreationResult(created, lifecycle, resolutions);
    }

    private Optional<AudioSummaryGeneration> findLatestGeneration(String tenantId,
            LabelTriggeredAudioSummaryRequest.SourceRef source, AudioSummaryVoiceType type) {
        return jdbc.sql("""
                        SELECT generation_id, voice_type, specification_version, attempt, status,
                               file_status, availability, omni_execution_id, file_ref, valid_until,
                               audio_ref, generation_finished, result_synchronized
                        FROM message_audio_summary_generation
                        WHERE tenant_id = :tenantId AND source_type = :sourceType AND source_ref = :sourceRef
                          AND voice_type = :voiceType AND specification_version = :specificationVersion
                        ORDER BY attempt DESC LIMIT 1 FOR UPDATE
                        """)
                .param("tenantId", tenantId).param("sourceType", source.type()).param("sourceRef", source.ref())
                .param("voiceType", type.name())
                .param("specificationVersion", AudioSummaryGeneration.SPECIFICATION_VERSION)
                .query(this::mapGeneration).optional();
    }

    private void insertGeneration(String tenantId, LabelTriggeredAudioSummaryRequest.SourceRef source,
            AudioSummaryGeneration generation) {
        jdbc.sql("""
                        INSERT INTO message_audio_summary_generation (
                            tenant_id, generation_id, source_type, source_ref, voice_type,
                            specification_version, attempt, status, file_status, availability
                        ) VALUES (:tenantId, :generationId, :sourceType, :sourceRef, :voiceType,
                                  :specificationVersion, :attempt, 'QUEUED', 'PENDING', 'NOT_READY')
                        """)
                .param("tenantId", tenantId).param("generationId", generation.generationId())
                .param("sourceType", source.type()).param("sourceRef", source.ref()).param("voiceType", generation.voiceType().name())
                .param("specificationVersion", generation.specificationVersion())
                .param("attempt", generation.attempt()).update();
    }

    private void linkGeneration(String tenantId, String requestId, AudioSummaryGeneration generation) {
        Optional<String> linked = jdbc.sql("""
                        SELECT generation_id FROM message_audio_summary_request_audio
                        WHERE tenant_id = :tenantId AND request_id = :requestId AND voice_type = :voiceType FOR UPDATE
                        """)
                .param("tenantId", tenantId).param("requestId", requestId).param("voiceType", generation.voiceType().name())
                .query(String.class).optional();
        if (linked.isEmpty()) {
            jdbc.sql("""
                            INSERT INTO message_audio_summary_request_audio
                                (tenant_id, request_id, voice_type, generation_id)
                            VALUES (:tenantId, :requestId, :voiceType, :generationId)
                            """)
                    .param("tenantId", tenantId).param("requestId", requestId).param("voiceType", generation.voiceType().name())
                    .param("generationId", generation.generationId()).update();
        } else if (!linked.get().equals(generation.generationId())) {
            jdbc.sql("""
                            UPDATE message_audio_summary_request_audio SET generation_id = :generationId
                            WHERE tenant_id = :tenantId AND request_id = :requestId AND voice_type = :voiceType
                            """)
                    .param("tenantId", tenantId).param("requestId", requestId).param("voiceType", generation.voiceType().name())
                    .param("generationId", generation.generationId()).update();
        }
    }

    private AudioSummaryGeneration mapGeneration(ResultSet rs, int row) throws SQLException {
        Object validUntil = rs.getObject("valid_until");
        return new AudioSummaryGeneration(rs.getString("generation_id"),
                AudioSummaryVoiceType.valueOf(rs.getString("voice_type")), rs.getString("specification_version"),
                rs.getInt("attempt"), AudioSummaryGeneration.Status.valueOf(rs.getString("status")),
                AudioSummaryGeneration.FileStatus.valueOf(rs.getString("file_status")),
                AudioSummaryGeneration.Availability.valueOf(rs.getString("availability")),
                rs.getString("omni_execution_id"), rs.getString("file_ref"),
                validUntil == null ? null : instant(validUntil), rs.getString("audio_ref"),
                rs.getBoolean("generation_finished"), rs.getBoolean("result_synchronized"));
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
