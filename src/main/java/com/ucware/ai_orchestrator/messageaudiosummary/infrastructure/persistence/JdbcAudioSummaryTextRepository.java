package com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.persistence;

import static com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryRequestException.Reason.PERSISTENCE_UNAVAILABLE;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryRequestException;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryTextRepository;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryText;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest.SourceRef;

@Repository
public class JdbcAudioSummaryTextRepository implements AudioSummaryTextRepository {

    private final JdbcClient jdbc;
    private final TransactionTemplate transactions;

    public JdbcAudioSummaryTextRepository(JdbcClient jdbc, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    @Override
    public Acquisition acquire(String tenantId, SourceRef source, String specificationVersion) {
        validateKey(tenantId, source, specificationVersion);
        return persist(() -> transactions.execute(transaction -> {
            // Serialize D/S summary acquisition on the existing canonical source request.
            String requestId = jdbc.sql("""
                            SELECT request_id FROM message_audio_summary_request
                            WHERE tenant_id = :tenantId AND source_type = :sourceType
                              AND source_ref = :sourceRef AND trigger_type = 'LABEL_MATCHED'
                            FOR UPDATE
                            """)
                    .param("tenantId", tenantId).param("sourceType", source.type())
                    .param("sourceRef", source.ref()).query(String.class).optional()
                    .orElseThrow(() -> new IllegalArgumentException("Source has no accepted request"));
            Optional<AudioSummaryText> latest = latest(tenantId, source, specificationVersion, true);
            if (latest.isPresent()) {
                if (latest.get().reusableAt(currentTime())) {
                    return new Acquisition(latest.get(), Resolution.REUSED);
                }
                if (latest.get().inProgress()) {
                    return new Acquisition(latest.get(), Resolution.WAITING);
                }
            }
            AudioSummaryText summary = new AudioSummaryText(UUID.randomUUID().toString(),
                    specificationVersion, latest.map(value -> value.attempt() + 1).orElse(1),
                    AudioSummaryText.Status.QUEUED, null, null, null);
            jdbc.sql("""
                            INSERT INTO message_audio_summary_text
                                (tenant_id, summary_id, request_id, source_type, source_ref,
                                 specification_version, attempt, status)
                            VALUES (:tenantId, :summaryId, :requestId, :sourceType, :sourceRef,
                                    :specificationVersion, :attempt, 'QUEUED')
                            """)
                    .param("tenantId", tenantId).param("summaryId", summary.summaryId())
                    .param("requestId", requestId).param("sourceType", source.type()).param("sourceRef", source.ref())
                    .param("specificationVersion", specificationVersion).param("attempt", summary.attempt()).update();
            return new Acquisition(summary, Resolution.CREATED);
        }));
    }

    @Override
    public Optional<AudioSummaryText> findReusable(String tenantId, SourceRef source, String specificationVersion) {
        validateKey(tenantId, source, specificationVersion);
        return persist(() -> latest(tenantId, source, specificationVersion, false)
                .filter(summary -> summary.reusableAt(currentTime())));
    }

    @Override
    public boolean start(String tenantId, String summaryId, String executionId) {
        validateExecution(tenantId, summaryId, executionId);
        return persist(() -> jdbc.sql("""
                        UPDATE message_audio_summary_text
                        SET status = 'RUNNING', omni_execution_id = :executionId, updated_at = CURRENT_TIMESTAMP
                        WHERE tenant_id = :tenantId AND summary_id = :summaryId AND status = 'QUEUED'
                        """)
                .param("tenantId", tenantId).param("summaryId", summaryId)
                .param("executionId", executionId).update() == 1);
    }

    @Override
    public boolean complete(String tenantId, String summaryId, String executionId, String text, Instant validUntil) {
        validateExecution(tenantId, summaryId, executionId);
        requireText(text, "text");
        if (validUntil == null) {
            throw new IllegalArgumentException("validUntil is required");
        }
        return persist(() -> jdbc.sql("""
                        UPDATE message_audio_summary_text
                        SET status = 'COMPLETED', summary_text = :text, valid_until = :validUntil,
                            updated_at = CURRENT_TIMESTAMP
                        WHERE tenant_id = :tenantId AND summary_id = :summaryId
                          AND omni_execution_id = :executionId AND status = 'RUNNING'
                        """)
                .param("tenantId", tenantId).param("summaryId", summaryId).param("executionId", executionId)
                .param("text", text).param("validUntil", Timestamp.from(validUntil)).update() == 1);
    }

    @Override
    public boolean fail(String tenantId, String summaryId, String executionId) {
        validateExecution(tenantId, summaryId, executionId);
        return persist(() -> jdbc.sql("""
                        UPDATE message_audio_summary_text SET status = 'FAILED', updated_at = CURRENT_TIMESTAMP
                        WHERE tenant_id = :tenantId AND summary_id = :summaryId
                          AND omni_execution_id = :executionId AND status = 'RUNNING'
                        """)
                .param("tenantId", tenantId).param("summaryId", summaryId)
                .param("executionId", executionId).update() == 1);
    }

    private Optional<AudioSummaryText> latest(String tenantId, SourceRef source, String version, boolean lock) {
        return jdbc.sql("""
                        SELECT summary_id, specification_version, attempt, status, omni_execution_id,
                               summary_text, valid_until
                        FROM message_audio_summary_text
                        WHERE tenant_id = :tenantId AND source_type = :sourceType AND source_ref = :sourceRef
                          AND specification_version = :version
                        ORDER BY attempt DESC LIMIT 1
                        """ + (lock ? " FOR UPDATE" : ""))
                .param("tenantId", tenantId).param("sourceType", source.type()).param("sourceRef", source.ref())
                .param("version", version).query(this::map).optional();
    }

    private AudioSummaryText map(ResultSet rs, int row) throws SQLException {
        Object validUntil = rs.getObject("valid_until");
        return new AudioSummaryText(rs.getString("summary_id"), rs.getString("specification_version"),
                rs.getInt("attempt"), AudioSummaryText.Status.valueOf(rs.getString("status")),
                rs.getString("omni_execution_id"), rs.getString("summary_text"),
                validUntil == null ? null : instant(validUntil));
    }

    private Instant currentTime() {
        return jdbc.sql("SELECT CURRENT_TIMESTAMP").query((rs, row) -> instant(rs.getObject(1))).single();
    }

    private static Instant instant(Object value) throws SQLException {
        if (value instanceof OffsetDateTime offset) {
            return offset.toInstant();
        }
        if (value instanceof Timestamp timestamp) {
            return timestamp.toInstant();
        }
        if (value instanceof Instant instant) {
            return instant;
        }
        throw new SQLException("Unsupported timestamp type");
    }

    private static void validateKey(String tenantId, SourceRef source, String version) {
        requireText(tenantId, "tenantId");
        if (source == null) {
            throw new IllegalArgumentException("source is required");
        }
        requireText(source.type(), "source.type");
        requireText(source.ref(), "source.ref");
        requireText(version, "specificationVersion");
    }

    private static void validateExecution(String tenantId, String summaryId, String executionId) {
        requireText(tenantId, "tenantId");
        requireText(summaryId, "summaryId");
        requireText(executionId, "executionId");
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " is required");
        }
    }

    private static <T> T persist(Supplier<T> action) {
        try {
            return action.get();
        } catch (DataAccessException exception) {
            throw new AudioSummaryRequestException(PERSISTENCE_UNAVAILABLE, exception);
        }
    }
}
