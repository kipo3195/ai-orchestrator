package com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.persistence;

import static com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryRequestException.Reason.*;

import java.util.Optional;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryRequestException;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.TestAudioSummaryMessageRepository;

@Repository
@ConditionalOnProperty(prefix = "message-audio-summary.test-api", name = "enabled", havingValue = "true")
public class JdbcTestAudioSummaryMessageRepository implements TestAudioSummaryMessageRepository {
    private final JdbcClient jdbc;
    private final ObjectMapper mapper;

    public JdbcTestAudioSummaryMessageRepository(JdbcClient jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    @Override
    public void save(String tenantId, StoredMessage message) {
        try {
            try {
                jdbc.sql("""
                        INSERT INTO message_audio_summary_test_message (tenant_id, message_ref, message_payload)
                        VALUES (:tenant, :ref, :payload)
                        """).param("tenant", tenantId).param("ref", message.message().messageRef())
                        .param("payload", mapper.writeValueAsString(message)).update();
            } catch (DuplicateKeyException duplicate) {
                // Lock the immutable source to serialize concurrent acceptance for this test message.
                var existing = jdbc.sql("""
                        SELECT message_payload FROM message_audio_summary_test_message
                        WHERE tenant_id = :tenant AND message_ref = :ref FOR UPDATE
                        """).param("tenant", tenantId).param("ref", message.message().messageRef())
                        .query(String.class).single();
                if (!message.equals(read(existing))) {
                    throw new AudioSummaryRequestException(CONTRACT_CONFLICT);
                }
            }
        } catch (DataAccessException | JsonProcessingException exception) {
            throw new AudioSummaryRequestException(PERSISTENCE_UNAVAILABLE, exception);
        }
    }

    @Override
    public Optional<StoredMessage> find(String tenantId, String messageRef) {
        try {
            return jdbc.sql("""
                    SELECT message_payload FROM message_audio_summary_test_message
                    WHERE tenant_id = :tenant AND message_ref = :ref
                    """).param("tenant", tenantId).param("ref", messageRef).query(String.class).optional().map(this::read);
        } catch (DataAccessException exception) {
            throw new AudioSummaryRequestException(PERSISTENCE_UNAVAILABLE, exception);
        }
    }

    private StoredMessage read(String payload) {
        try {
            return mapper.readValue(payload, StoredMessage.class);
        } catch (JsonProcessingException exception) {
            throw new AudioSummaryRequestException(PERSISTENCE_UNAVAILABLE, exception);
        }
    }
}
