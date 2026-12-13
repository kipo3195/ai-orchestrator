package com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.persistence;

import static com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryRequestException.Reason.*;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryRequestException;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryExecutionGateway.AudioOptions;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryExecutionGateway.Command;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryExecutionGateway.Input;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryExecutionGateway.Message;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryExecutionGateway.Voice;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryExecutionRepository;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryExecutionResult;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryExecutionResult.Audio;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryExecutionResult.Chunk;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryExecutionResult.Status;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryExecutionResult.UiPart;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryVoiceType;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest.SourceRef;

@Repository
public class JdbcAudioSummaryExecutionRepository implements AudioSummaryExecutionRepository {
    private final JdbcClient jdbc;
    private final ObjectMapper mapper;
    private final TransactionTemplate transactions;

    public JdbcAudioSummaryExecutionRepository(JdbcClient jdbc, ObjectMapper mapper,
            PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    @Override public List<Pending> pending(int limit) { return findPending(null, null, limit); }
    @Override public List<Pending> pending(String tenantId, SourceRef source) { return findPending(tenantId, source, null); }

    private List<Pending> findPending(String tenantId, SourceRef source, Integer limit) {
        return persist(() -> {
            var query = jdbc.sql("""
                    SELECT g.tenant_id, g.generation_id, g.source_type, g.source_ref, g.voice_type,
                           g.specification_version, a.request_id
                    FROM message_audio_summary_generation g
                    JOIN message_audio_summary_request_audio a
                      ON a.tenant_id = g.tenant_id AND a.generation_id = g.generation_id
                    WHERE g.status = 'QUEUED' AND g.specification_version = 'v2'
                      AND a.request_id = (SELECT MIN(shared.request_id) FROM message_audio_summary_request_audio shared
                          WHERE shared.tenant_id = g.tenant_id AND shared.generation_id = g.generation_id)
                    """ + (source == null ? "" : " AND g.tenant_id = :tenantId AND g.source_type = :sourceType AND g.source_ref = :sourceRef")
                    + " ORDER BY g.updated_at, g.generation_id" + (limit == null ? "" : " LIMIT :limit"));
            if (source != null) {
                query = query.param("tenantId", tenantId).param("sourceType", source.type()).param("sourceRef", source.ref());
            }
            if (limit != null) { query = query.param("limit", limit); }
            return query.query((rs, row) -> new Pending(rs.getString("tenant_id"), rs.getString("generation_id"),
                    new SourceRef(rs.getString("source_type"), rs.getString("source_ref")),
                    AudioSummaryVoiceType.valueOf(rs.getString("voice_type")), rs.getString("specification_version"), rs.getString("request_id"),
                    recipientIds(rs.getString("tenant_id"), rs.getString("request_id")))).list();
        });
    }

    private List<String> recipientIds(String tenantId, String requestId) {
        return jdbc.sql("""
                SELECT user_id FROM message_audio_summary_recipient
                WHERE tenant_id = :tenantId AND request_id = :requestId AND eligible = TRUE ORDER BY user_id
                """).param("tenantId", tenantId).param("requestId", requestId).query(String.class).list();
    }

    @Override public Optional<Command> prepare(Pending pending, Message message) {
        return persist(() -> transactions.execute(transaction -> {
            // The same source lock serializes acceptance and D/S execution preparation.
            AudioSummarySourceLock.lock(jdbc, pending.tenantId(), pending.source());
            var queued = jdbc.sql("""
                    SELECT generation_id, voice_type FROM message_audio_summary_generation
                    WHERE tenant_id = :tenantId AND source_type = :sourceType AND source_ref = :sourceRef
                      AND specification_version = :spec AND status = 'QUEUED' ORDER BY voice_type FOR UPDATE
                    """).param("tenantId", pending.tenantId()).param("sourceType", pending.source().type())
                    .param("sourceRef", pending.source().ref()).param("spec", pending.specificationVersion())
                    .query((rs, row) -> new Generation(rs.getString(1), AudioSummaryVoiceType.valueOf(rs.getString(2)))).list();
            if (queued.stream().noneMatch(g -> g.id().equals(pending.generationId()))) { return Optional.empty(); }
            if (message == null) { throw new IllegalArgumentException("Message context required"); }
            var type = AudioSummaryVoiceType.aggregate(queued.stream().map(Generation::type).toList());
            var command = new Command(UUID.randomUUID().toString(), pending.tenantId(), Command.TASK_TYPE,
                    Command.CONTRACT_VERSION, new Input(pending.requestId(), "MESSAGE", message, new Voice(type), new AudioOptions("ko", "wav")));
            jdbc.sql("""
                    INSERT INTO message_audio_summary_execution
                        (tenant_id, execution_id, generation_id, contract_version, request_payload, status, next_poll_at)
                    VALUES (:tenantId, :id, :generationId, 2, :payload, 'RUNNING', :nextPoll)
                    """).param("tenantId", pending.tenantId()).param("id", command.executionId())
                    .param("generationId", queued.get(0).id()).param("payload", write(command))
                    .param("nextPoll", Timestamp.from(currentTime().plusSeconds(30))).update();
            for (var generation : queued) {
                jdbc.sql("""
                        INSERT INTO message_audio_summary_execution_audio
                            (tenant_id, execution_id, generation_id, requested_voice_type)
                        VALUES (:tenantId, :id, :generationId, :type)
                        """).param("tenantId", pending.tenantId()).param("id", command.executionId())
                        .param("generationId", generation.id()).param("type", generation.type().name()).update();
                jdbc.sql("""
                        UPDATE message_audio_summary_generation SET status = 'RUNNING', omni_execution_id = :id,
                            updated_at = CURRENT_TIMESTAMP WHERE tenant_id = :tenantId AND generation_id = :generationId
                        """).param("tenantId", pending.tenantId()).param("id", command.executionId())
                        .param("generationId", generation.id()).update();
            }
            return Optional.of(command);
        }));
    }

    @Override public List<Command> running(int limit) {
        return persist(() -> jdbc.sql("""
                SELECT request_payload FROM message_audio_summary_execution
                WHERE contract_version = 2 AND status = 'RUNNING' AND next_poll_at <= CURRENT_TIMESTAMP
                ORDER BY next_poll_at, execution_id LIMIT :limit
                """).param("limit", limit).query((rs, row) -> read(rs.getString(1))).list());
    }
    @Override public boolean beginPoll(String tenantId, String executionId, int maxPollAttempts) {
        return persist(() -> transactions.execute(transaction -> {
            var attempts = jdbc.sql("""
                    SELECT poll_attempts FROM message_audio_summary_execution
                    WHERE tenant_id = :tenantId AND execution_id = :id AND status = 'RUNNING'
                      AND next_poll_at <= CURRENT_TIMESTAMP FOR UPDATE
                    """).param("tenantId", tenantId).param("id", executionId).query(Integer.class).optional();
            if (attempts.isEmpty()) { return false; }
            if (attempts.get() >= maxPollAttempts) {
                failExhausted(tenantId, executionId, maxPollAttempts);
                return false;
            }
            jdbc.sql("""
                    UPDATE message_audio_summary_execution
                    SET next_poll_at = :nextPoll, poll_attempts = poll_attempts + 1
                    WHERE tenant_id = :tenantId AND execution_id = :id
                    """).param("tenantId", tenantId).param("id", executionId)
                    .param("nextPoll", Timestamp.from(currentTime().plusSeconds(30))).update();
            return true;
        }));
    }

    @Override public void failExhausted(String tenantId, String executionId, int maxPollAttempts) {
        persist(() -> transactions.execute(transaction -> {
            var exhausted = jdbc.sql("""
                    SELECT execution_id FROM message_audio_summary_execution
                    WHERE tenant_id = :tenantId AND execution_id = :id AND status = 'RUNNING'
                      AND poll_attempts >= :maxAttempts FOR UPDATE
                    """).param("tenantId", tenantId).param("id", executionId).param("maxAttempts", maxPollAttempts)
                    .query(String.class).optional();
            if (exhausted.isEmpty()) { return null; }
            for (var mapping : mappings(tenantId, executionId)) {
                if ("RUNNING".equals(mapping.status())) {
                    setVoiceTerminal(tenantId, executionId, mapping, Status.FAILED, "AI_POLL_ATTEMPTS_EXHAUSTED");
                }
                refreshAvailability(tenantId, executionId, mapping.generationId());
            }
            // Preserve voices that already finished, including a missing execution-level completion event.
            var finished = mappings(tenantId, executionId);
            String status = finished.stream().anyMatch(m -> "FAILED".equals(m.status())) ? "FAILED"
                    : finished.stream().anyMatch(m -> "CANCELLED".equals(m.status())) ? "CANCELLED" : "SUCCEEDED";
            jdbc.sql("""
                    UPDATE message_audio_summary_execution SET status = :status, updated_at = CURRENT_TIMESTAMP
                    WHERE tenant_id = :tenantId AND execution_id = :id
                    """).param("tenantId", tenantId).param("id", executionId).param("status", status).update();
            return null;
        }));
    }
    @Override public void postponePending(Pending pending) {
        persist(() -> jdbc.sql("""
                UPDATE message_audio_summary_generation SET updated_at = CURRENT_TIMESTAMP
                WHERE tenant_id = :tenantId AND generation_id = :id AND status = 'QUEUED'
                """).param("tenantId", pending.tenantId()).param("id", pending.generationId()).update());
    }

    @Override public boolean apply(String tenantId, AudioSummaryExecutionResult response) {
        if (response == null) { throw new IllegalArgumentException("Execution result required"); }
        response.validate();
        return persist(() -> transactions.execute(transaction -> {
            var stored = jdbc.sql("""
                    SELECT request_payload, status FROM message_audio_summary_execution
                    WHERE tenant_id = :tenantId AND execution_id = :id AND contract_version = 2 FOR UPDATE
                    """).param("tenantId", tenantId).param("id", response.executionId())
                    .query((rs, row) -> new Stored(read(rs.getString(1)), rs.getString(2))).optional()
                    .orElseThrow(() -> new AudioSummaryRequestException(EXECUTION_NOT_FOUND));
            if (!"RUNNING".equals(stored.status())) { return false; }
            var mappings = mappings(tenantId, response.executionId());
            boolean changed = false;
            if (response.result() != null) {
                var sourceRef = jdbc.sql("""
                        SELECT source_ref FROM message_audio_summary_generation
                        WHERE tenant_id = :tenantId AND generation_id = :id
                        """).param("tenantId", tenantId).param("id", mappings.get(0).generationId()).query(String.class).single();
                require(sourceRef.equals(response.result().messageRef()));
                if (!response.result().uiParts().isEmpty()) {
                    var savedParts = parts(tenantId, response.executionId());
                    require(savedParts.isEmpty() || (savedParts.size() == response.result().uiParts().size()
                            && savedParts.containsAll(response.result().uiParts())));
                }
                for (var part : response.result().uiParts()) { changed |= storePart(tenantId, response.executionId(), part); }
                for (var audio : response.result().audio()) {
                    var mapping = mappings.stream().filter(m -> m.type() == audio.requestedVoiceType()).findFirst()
                            .orElseThrow(() -> new AudioSummaryRequestException(CONTRACT_CONFLICT));
                    changed |= storeAudio(tenantId, response.executionId(), mapping, audio);
                }
            }
            if (AudioSummaryExecutionResult.terminal(response.status())) {
                finish(tenantId, response, mappings);
                changed = true;
            }
            // A late SCRIPT_READY can make already stored chunks playable. Refresh both D and S.
            for (var mapping : mappings) {
                refreshAvailability(tenantId, response.executionId(), mapping.generationId());
            }
            for (var mapping : mappings) {
                AudioSummaryReadyNotificationEnqueuer.enqueue(jdbc, mapper, tenantId, mapping.generationId());
            }
            return changed;
        }));
    }

    private boolean storePart(String tenantId, String executionId, UiPart part) {
        var old = jdbc.sql("""
                SELECT ui_text FROM message_audio_summary_ui_part
                WHERE tenant_id = :tenantId AND execution_id = :id AND chunk_index = :idx
                """).param("tenantId", tenantId).param("id", executionId).param("idx", part.chunkIndex()).query(String.class).optional();
        if (old.isPresent()) { require(old.get().equals(part.uiText())); return false; }
        jdbc.sql("""
                INSERT INTO message_audio_summary_ui_part (tenant_id, execution_id, chunk_index, ui_text)
                VALUES (:tenantId, :id, :idx, :text)
                """).param("tenantId", tenantId).param("id", executionId).param("idx", part.chunkIndex()).param("text", part.uiText()).update();
        return true;
    }

    private boolean storeAudio(String tenantId, String executionId, Mapping mapping, Audio audio) {
        // Voice fallback is deliberately deferred. Do not accept an untracked change of voice.
        require(audio.voiceType() == mapping.type());
        if (mapping.audioRef() != null) {
            require(mapping.audioRef().equals(audio.audioRef()) && mapping.voiceType() == audio.voiceType()
                    && java.util.Objects.equals(mapping.profileVersion(), audio.voiceProfileVersion()));
        } else {
            boolean used = jdbc.sql("""
                    SELECT COUNT(*) FROM message_audio_summary_execution_audio WHERE tenant_id = :tenantId AND audio_ref = :ref
                    """).param("tenantId", tenantId).param("ref", audio.audioRef()).query(Integer.class).single() != 0;
            require(!used);
        }
        if (!"RUNNING".equals(mapping.status())) {
            // A delayed PART_READY cannot reopen a finished voice. Conflicting terminal snapshots are rejected.
            require(audio.status() == Status.RUNNING || audio.status().name().equals(mapping.status()));
            for (var chunk : audio.chunks()) { require(chunks(tenantId, mapping.generationId()).contains(chunk)); }
            if (audio.status() == Status.SUCCEEDED) { requireCompleteAudio(tenantId, executionId, mapping.generationId(), audio); }
            return false;
        }
        boolean changed = mapping.audioRef() == null;
        jdbc.sql("""
                UPDATE message_audio_summary_execution_audio SET audio_ref = :ref, voice_type = :voice,
                    voice_profile_version = :profile WHERE tenant_id = :tenantId AND execution_id = :id AND requested_voice_type = :type
                """).param("ref", audio.audioRef()).param("voice", audio.voiceType().name()).param("profile", audio.voiceProfileVersion())
                .param("tenantId", tenantId).param("id", executionId).param("type", mapping.type().name()).update();
        jdbc.sql("""
                UPDATE message_audio_summary_generation SET audio_ref = :ref
                WHERE tenant_id = :tenantId AND generation_id = :id AND omni_execution_id = :executionId
                """).param("ref", audio.audioRef()).param("tenantId", tenantId).param("id", mapping.generationId())
                .param("executionId", executionId).update();
        for (var chunk : audio.chunks()) { changed |= storeChunk(tenantId, mapping.generationId(), chunk); }
        if (audio.status() == Status.SUCCEEDED) {
            requireCompleteAudio(tenantId, executionId, mapping.generationId(), audio);
        }
        if (AudioSummaryExecutionResult.terminal(audio.status())) {
            setVoiceTerminal(tenantId, executionId, mapping, audio.status(), audio.failureReason());
            changed = true;
        }
        return changed;
    }

    private void requireCompleteAudio(String tenantId, String executionId, String generationId, Audio audio) {
        var script = parts(tenantId, executionId);
        var saved = chunks(tenantId, generationId);
        require(!script.isEmpty() && script.size() == saved.size() && saved.size() == audio.chunks().size()
                && saved.containsAll(audio.chunks()));
        for (int i = 0; i < script.size(); i++) {
            require(script.get(i).chunkIndex() == i && saved.get(i).chunkIndex() == i);
        }
    }

    private boolean storeChunk(String tenantId, String generationId, Chunk chunk) {
        var old = chunks(tenantId, generationId).stream().filter(c -> c.chunkIndex() == chunk.chunkIndex()).findFirst();
        if (old.isPresent()) { require(old.get().equals(chunk)); return false; }
        jdbc.sql("""
                INSERT INTO message_audio_summary_audio_chunk
                    (tenant_id, generation_id, chunk_index, chunk_ref, format, duration_ms, size_bytes, expires_at)
                VALUES (:tenantId, :id, :idx, :ref, :format, :duration, :size, :expires)
                """).param("tenantId", tenantId).param("id", generationId).param("idx", chunk.chunkIndex())
                .param("ref", chunk.chunkRef()).param("format", chunk.format()).param("duration", chunk.durationMs())
                .param("size", chunk.sizeBytes()).param("expires", Timestamp.from(chunk.expiresAt())).update();
        return true;
    }

    private void finish(String tenantId, AudioSummaryExecutionResult response, List<Mapping> original) {
        if (response.result() == null) {
            require(response.status() != Status.SUCCEEDED);
            for (var mapping : mappings(tenantId, response.executionId())) {
                if ("RUNNING".equals(mapping.status())) {
                    setVoiceTerminal(tenantId, response.executionId(), mapping, response.status(), response.failureReason());
                }
            }
        } else {
            // Terminal status is a cumulative snapshot, not just a "finished" flag.
            require(response.result().audio().size() == original.size());
            for (var audio : response.result().audio()) {
                require(AudioSummaryExecutionResult.terminal(audio.status()));
                var mapping = original.stream().filter(m -> m.type() == audio.requestedVoiceType()).findFirst().orElseThrow();
                require(chunks(tenantId, mapping.generationId()).size() == audio.chunks().size());
                if (audio.status() == Status.SUCCEEDED) { require(!response.result().uiParts().isEmpty()); }
            }
        }
        var finalMappings = mappings(tenantId, response.executionId());
        require(finalMappings.stream().noneMatch(m -> "RUNNING".equals(m.status())));
        if (response.status() == Status.SUCCEEDED) {
            require(finalMappings.stream().allMatch(m -> "SUCCEEDED".equals(m.status())));
        } else if (response.status() == Status.FAILED) {
            require(finalMappings.stream().anyMatch(m -> "FAILED".equals(m.status())));
        } else {
            require(finalMappings.stream().anyMatch(m -> "CANCELLED".equals(m.status())));
        }
        jdbc.sql("""
                UPDATE message_audio_summary_execution SET status = :status, updated_at = CURRENT_TIMESTAMP
                WHERE tenant_id = :tenantId AND execution_id = :id
                """).param("tenantId", tenantId).param("id", response.executionId()).param("status", response.status().name()).update();
    }

    private void setVoiceTerminal(String tenantId, String executionId, Mapping mapping, Status status, String reason) {
        jdbc.sql("""
                UPDATE message_audio_summary_execution_audio SET status = :status, failure_reason = :reason
                WHERE tenant_id = :tenantId AND execution_id = :id AND requested_voice_type = :type AND status = 'RUNNING'
                """).param("tenantId", tenantId).param("id", executionId).param("type", mapping.type().name())
                .param("status", status.name()).param("reason", reason).update();
        // The existing generation table groups unsuccessful attempts as FAILED; mapping retains CANCELLED separately.
        jdbc.sql("""
                UPDATE message_audio_summary_generation SET status = :status, file_status = :fileStatus,
                    generation_finished = TRUE, result_synchronized = :synced, updated_at = CURRENT_TIMESTAMP
                WHERE tenant_id = :tenantId AND generation_id = :id AND omni_execution_id = :executionId
                """).param("tenantId", tenantId).param("id", mapping.generationId()).param("executionId", executionId)
                .param("status", status == Status.SUCCEEDED ? "COMPLETED" : "FAILED")
                .param("fileStatus", status == Status.SUCCEEDED ? "STORED" : "FAILED")
                .param("synced", status == Status.SUCCEEDED).update();
    }

    private void refreshAvailability(String tenantId, String executionId, String generationId) {
        var state = jdbc.sql("""
                SELECT status FROM message_audio_summary_execution_audio WHERE tenant_id = :tenantId AND generation_id = :id
                """).param("tenantId", tenantId).param("id", generationId).query(String.class).single();
        var parts = parts(tenantId, executionId);
        var chunks = chunks(tenantId, generationId);
        Instant now = currentTime();
        int through = -1;
        Instant validUntil = null;
        for (var chunk : chunks) {
            int next = through + 1;
            if (chunk.chunkIndex() != next || parts.stream().noneMatch(p -> p.chunkIndex() == next)
                    || !chunk.expiresAt().isAfter(now)) { break; }
            through = next;
            validUntil = validUntil == null || chunk.expiresAt().isBefore(validUntil) ? chunk.expiresAt() : validUntil;
        }
        boolean failed = state.equals("FAILED") || state.equals("CANCELLED");
        String availability = failed ? "UNAVAILABLE" : through < 0 ? (state.equals("SUCCEEDED") ? "UNAVAILABLE" : "NOT_READY")
                : state.equals("SUCCEEDED") && through + 1 == parts.size() ? "AVAILABLE" : "PARTIALLY_AVAILABLE";
        jdbc.sql("""
                UPDATE message_audio_summary_generation SET availability = :availability, valid_until = :validUntil,
                    updated_at = CURRENT_TIMESTAMP WHERE tenant_id = :tenantId AND generation_id = :id
                """).param("tenantId", tenantId).param("id", generationId).param("availability", availability)
                .param("validUntil", validUntil == null ? null : Timestamp.from(validUntil)).update();
    }

    private List<UiPart> parts(String tenantId, String executionId) {
        return jdbc.sql("""
                SELECT chunk_index, ui_text FROM message_audio_summary_ui_part
                WHERE tenant_id = :tenantId AND execution_id = :id ORDER BY chunk_index
                """).param("tenantId", tenantId).param("id", executionId)
                .query((rs, row) -> new UiPart(rs.getInt(1), rs.getString(2))).list();
    }
    private List<Chunk> chunks(String tenantId, String generationId) {
        return jdbc.sql("""
                SELECT chunk_index, chunk_ref, format, duration_ms, size_bytes, expires_at FROM message_audio_summary_audio_chunk
                WHERE tenant_id = :tenantId AND generation_id = :id ORDER BY chunk_index
                """).param("tenantId", tenantId).param("id", generationId)
                .query((rs, row) -> new Chunk(rs.getInt(1), rs.getString(2), rs.getString(3), rs.getLong(4), rs.getLong(5), instant(rs.getObject(6)))).list();
    }
    private List<Mapping> mappings(String tenantId, String executionId) {
        return jdbc.sql("""
                SELECT generation_id, requested_voice_type, status, audio_ref, voice_type, voice_profile_version
                FROM message_audio_summary_execution_audio WHERE tenant_id = :tenantId AND execution_id = :id ORDER BY requested_voice_type
                """).param("tenantId", tenantId).param("id", executionId).query((rs, row) -> new Mapping(rs.getString(1),
                AudioSummaryVoiceType.valueOf(rs.getString(2)), rs.getString(3), rs.getString(4),
                rs.getString(5) == null ? null : AudioSummaryVoiceType.valueOf(rs.getString(5)), rs.getString(6))).list();
    }
    private Instant currentTime() { return jdbc.sql("SELECT CURRENT_TIMESTAMP").query((rs, row) -> instant(rs.getObject(1))).single(); }
    private static Instant instant(Object value) {
        if (value instanceof OffsetDateTime offset) { return offset.toInstant(); }
        if (value instanceof Timestamp timestamp) { return timestamp.toInstant(); }
        return (Instant) value;
    }
    private static void require(boolean condition) { if (!condition) { throw new AudioSummaryRequestException(CONTRACT_CONFLICT); } }
    private String write(Command command) {
        try { return mapper.writeValueAsString(command); }
        catch (JsonProcessingException exception) { throw new AudioSummaryRequestException(PERSISTENCE_UNAVAILABLE, exception); }
    }
    private Command read(String payload) {
        try { return mapper.readValue(payload, Command.class); }
        catch (JsonProcessingException exception) { throw new AudioSummaryRequestException(PERSISTENCE_UNAVAILABLE, exception); }
    }
    private <T> T persist(Supplier<T> operation) {
        try { return operation.get(); }
        catch (DataAccessException exception) { throw new AudioSummaryRequestException(PERSISTENCE_UNAVAILABLE, exception); }
    }
    private record Generation(String id, AudioSummaryVoiceType type) { }
    private record Stored(Command command, String status) { }
    private record Mapping(String generationId, AudioSummaryVoiceType type, String status, String audioRef,
            AudioSummaryVoiceType voiceType, String profileVersion) { }
}
