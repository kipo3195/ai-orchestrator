package com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.persistence;

import static com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryVoiceType.*;
import static com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryRepository.Resolution.*;
import static org.assertj.core.api.Assertions.*;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryRequestException;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryRepository.CreationResult;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryLifecycle.RecipientAssessment;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryGeneration;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryVoiceType;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest.Recipient;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest.SourceRef;

@ActiveProfiles("test")
@JdbcTest
@Import({JdbcAudioSummaryRepository.class, JdbcAudioSummaryRepositoryTests.Config.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class JdbcAudioSummaryRepositoryTests {
    private static final Instant NOW = Instant.parse("2026-12-03T00:00:00Z");
    private static final List<RecipientAssessment> ASSESSMENTS = List.of(new RecipientAssessment("user-1", true, null));

    @TestConfiguration(proxyBeanMethods = false)
    static class Config {
        @Bean ObjectMapper objectMapper() { return new ObjectMapper().findAndRegisterModules(); }
    }

    @Autowired JdbcAudioSummaryRepository repository;
    @Autowired JdbcTemplate jdbc;

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM message_audio_summary_request");
        jdbc.update("DELETE FROM message_audio_summary_generation");
        jdbc.update("DELETE FROM message_audio_summary_source_lock");
    }

    @Test
    void storesRequestAndAssessmentsAndReturnsExistingForRetransmission() {
        var request = request("ucware", "r-1", "t-1", "m-1");
        var first = repository.create(request, D, ASSESSMENTS);
        var repeated = repository.create(request, D, ASSESSMENTS);
        assertThat(first.created()).isTrue();
        assertThat(first.lifecycle().request()).isEqualTo(request);
        assertThat(first.lifecycle().recipients()).isEqualTo(ASSESSMENTS);
        assertThat(first.lifecycle().status().name()).isEqualTo("DETECTED");
        assertThat(repeated.created()).isFalse();
        assertThat(repeated.lifecycle()).isEqualTo(first.lifecycle());
        assertCounts(1, 1, 1);
        assertThat(jdbc.queryForObject("SELECT delivery_mode FROM message_audio_summary_request", String.class))
                .isEqualTo("RECIPIENT_PUSH");
    }

    @Test
    void differentRequestIdsKeepTheirOwnLifecycleAndShareTheGeneration() {
        repository.create(request("ucware", "r-1", "t-1", "m-1"), D, ASSESSMENTS);
        var alias = request("ucware", "r-2", "t-2", "m-1");
        var result = repository.create(alias, D, ASSESSMENTS);
        assertThat(result.created()).isTrue();
        assertThat(result.lifecycle().request().requestId()).isEqualTo("r-2");
        assertThat(result.generations().get(0).resolution()).isEqualTo(WAITING);
        assertThat(repository.create(alias, D, ASSESSMENTS).created()).isFalse();
        assertConflict(request("ucware", "r-2", "t-2", "m-2"));
        assertCounts(2, 2, 2);
        assertGenerationCounts(1, 2);
    }

    @Test
    void sameRequestWithDifferentInputIsConflict() {
        repository.create(request("ucware", "r-1", "t-1", "m-1"), D, ASSESSMENTS);
        assertConflict(request("ucware", "r-1", "t-1", "m-2"));
        assertConflict(request("ucware", "r-1", "t-2", "m-1"));
        var changedTime = new LabelTriggeredAudioSummaryRequest("r-1", "t-1", "ucware", "LABEL_MATCHED",
                new SourceRef("MESSAGE", "m-1"), request("ucware", "r-1", "t-1", "m-1").recipients(),
                NOW.plusSeconds(1), NOW.plusSeconds(300), D);
        assertConflict(changedTime);
        assertCounts(1, 1, 1);
    }

    @Test
    void independentRequestCanHaveDifferentLabelsForTheSameSource() {
        repository.create(request("ucware", "r-1", "t-1", "m-1"), D, ASSESSMENTS);
        var changedLabels = new LabelTriggeredAudioSummaryRequest("r-2", "t-2", "ucware", "LABEL_MATCHED",
                new SourceRef("MESSAGE", "m-1"),
                List.of(new Recipient("user-1", D, List.of("other"), List.of("other"))),
                NOW, NOW.plusSeconds(300), D);
        var result = repository.create(changedLabels, D, ASSESSMENTS);
        assertThat(result.created()).isTrue();
        assertThat(result.generations().get(0).resolution()).isEqualTo(WAITING);
        assertCounts(2, 2, 2);
        assertGenerationCounts(1, 2);
    }

    @Test
    void differentRequestIdsMayShareATriggerAndReuseCompletedAudio() {
        seedGeneration("ucware", "cached-d", D, "v2", "COMPLETED", "STORED", "file-d", 3600);
        var first = repository.create(request("ucware", "1111", "same-trigger", "m-1"), D, ASSESSMENTS);
        var second = repository.create(request("ucware", "2222", "same-trigger", "m-1"), D, ASSESSMENTS);
        assertThat(first.created()).isTrue();
        assertThat(second.created()).isTrue();
        assertThat(second.lifecycle().request().requestId()).isEqualTo("2222");
        assertThat(second.generations().get(0).resolution()).isEqualTo(REUSED);
        assertThat(second.generations().get(0).generation().generationId()).isEqualTo("cached-d");
        assertCounts(2, 2, 2);
        assertGenerationCounts(1, 2);
    }

    @Test
    void recipientAndLabelOrderingDoesNotChangeImmutableInput() {
        var first = new LabelTriggeredAudioSummaryRequest("r-1", "t-1", "ucware", "LABEL_MATCHED",
                new SourceRef("MESSAGE", "m-1"), List.of(
                        new Recipient("user-2", D, List.of("b", "a"), List.of("b", "a")),
                        new Recipient("user-1", D, List.of("label-1"), List.of("label-1"))),
                NOW, NOW.plusSeconds(300), D);
        var reordered = new LabelTriggeredAudioSummaryRequest("r-1", "t-1", "ucware", "LABEL_MATCHED",
                new SourceRef("MESSAGE", "m-1"), List.of(
                        new Recipient("user-1", D, List.of("label-1"), List.of("label-1")),
                        new Recipient("user-2", D, List.of("a", "b"), List.of("a", "b"))),
                NOW, NOW.plusSeconds(300), D);
        var assessments = List.of(new RecipientAssessment("user-1", true, null),
                new RecipientAssessment("user-2", true, null));
        repository.create(first, D, assessments);
        assertThat(repository.create(reordered, D, assessments).created()).isFalse();
        assertCounts(1, 2, 1);
    }

    @Test
    void tenantBoundariesKeepIdenticalIdentifiersIndependent() {
        repository.create(request("tenant-1", "r-1", "t-1", "m-1"), D, ASSESSMENTS);
        assertThat(repository.create(request("tenant-2", "r-1", "t-1", "m-1"), D, ASSESSMENTS).created()).isTrue();
        assertCounts(2, 2, 2);
    }

    @Test
    void concurrentIndependentRequestsCreateSeparateLifecyclesAndOneGeneration() throws Exception {
        int count = 6;
        var executor = Executors.newFixedThreadPool(count);
        var ready = new CountDownLatch(count);
        var start = new CountDownLatch(1);
        List<Future<CreationResult>> tasks = new ArrayList<>();
        try {
            for (int i = 0; i < count; i++) {
                int index = i;
                tasks.add(executor.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) { throw new IllegalStateException("Start timed out"); }
                    return repository.create(request("ucware", "r-" + index, "t-" + index, "m-1"), D, ASSESSMENTS);
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<CreationResult> results = new ArrayList<>();
            for (var task : tasks) { results.add(task.get(15, TimeUnit.SECONDS)); }
            assertThat(results.stream().filter(CreationResult::created).count()).isEqualTo(count);
            assertThat(results.stream().map(r -> r.lifecycle().request().requestId()).distinct()).hasSize(count);
            assertCounts(count, count, count);
            assertThat(results.stream().flatMap(r -> r.generations().stream())
                    .filter(g -> g.resolution() == CREATED).count()).isEqualTo(1);
            assertGenerationCounts(1, count);
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void recipientInsertFailureRollsBackEveryAcceptanceRow() {
        var invalid = List.of(ASSESSMENTS.get(0), ASSESSMENTS.get(0));
        assertThatThrownBy(() -> repository.create(request("ucware", "r-1", "t-1", "m-1"), D, invalid))
                .isInstanceOfSatisfying(AudioSummaryRequestException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(AudioSummaryRequestException.Reason.PERSISTENCE_UNAVAILABLE));
        assertCounts(0, 0, 0);
    }

    @Test
    void registersSeparateDAndSGenerationsAndWaitsOnRetransmission() {
        var request = bothVoices();
        var assessments = bothAssessments();
        var result = repository.create(request, A, assessments);
        assertThat(result.generations()).extracting(r -> r.generation().voiceType()).containsExactly(D, S);
        assertThat(result.generations()).allSatisfy(r -> {
            assertThat(r.resolution()).isEqualTo(CREATED);
            assertThat(r.generation().status()).isEqualTo(AudioSummaryGeneration.Status.QUEUED);
            assertThat(r.generation().fileStatus()).isEqualTo(AudioSummaryGeneration.FileStatus.PENDING);
            assertThat(r.generation().availability()).isEqualTo(AudioSummaryGeneration.Availability.NOT_READY);
            assertThat(r.generation().attempt()).isEqualTo(1);
        });
        var repeated = repository.create(request, A, assessments);
        assertThat(repeated.generations()).allSatisfy(r -> assertThat(r.resolution()).isEqualTo(WAITING));
        assertThat(repeated.generations()).extracting(r -> r.generation().generationId())
                .containsExactlyElementsOf(result.generations().stream().map(r -> r.generation().generationId()).toList());
        assertGenerationCounts(2, 2);
    }

    @Test
    void reusesValidDAndOnlyCreatesMissingS() {
        seedGeneration("ucware", "cached-d", D, "v2", "COMPLETED", "STORED", "file-d", 3600);
        var result = repository.create(bothVoices(), A, bothAssessments());
        assertThat(result.generations()).extracting(r -> r.resolution()).containsExactly(REUSED, CREATED);
        assertThat(result.generations().get(0).generation().fileRef()).isEqualTo("file-d");
        assertThat(result.generations().get(0).generation().availability()).isEqualTo(AudioSummaryGeneration.Availability.AVAILABLE);
        assertThat(jdbc.queryForObject("SELECT generation_id FROM message_audio_summary_request_audio WHERE voice_type = 'D'",
                String.class)).isEqualTo("cached-d");
        assertGenerationCounts(2, 2);
    }

    @Test
    void attachesToRunningConversionInsteadOfCreatingAnotherExecution() {
        seedGeneration("ucware", "running-d", D, "v2", "RUNNING", "CONVERTING", null, null);
        var result = repository.create(request("ucware", "r-1", "t-1", "m-1"), D, ASSESSMENTS);
        assertThat(result.generations().get(0).resolution()).isEqualTo(WAITING);
        assertThat(result.generations().get(0).generation().fileStatus())
                .isEqualTo(AudioSummaryGeneration.FileStatus.CONVERTING);
        assertGenerationCounts(1, 1);
    }

    @Test
    void queuedGenerationPersistsNotReadyAndReturnsItOnRetransmission() {
        var request = request("ucware", "r-1", "t-1", "m-1");
        repository.create(request, D, ASSESSMENTS);
        assertThat(jdbc.queryForObject("SELECT availability FROM message_audio_summary_generation", String.class))
                .isEqualTo("NOT_READY");
        var repeated = repository.create(request, D, ASSESSMENTS);
        assertThat(repeated.generations().get(0).generation().availability())
                .isEqualTo(AudioSummaryGeneration.Availability.NOT_READY);
        assertThat(repeated.generations().get(0).resolution()).isEqualTo(WAITING);
        assertGenerationCounts(1, 1);
    }

    @Test
    void partiallyAvailableRunningGenerationRemainsSharedInsteadOfBeingRegenerated() {
        seedGeneration("ucware", "partial-d", D, "v2", "RUNNING", "CONVERTING", null, null);
        jdbc.update("UPDATE message_audio_summary_generation SET availability = 'PARTIALLY_AVAILABLE'");
        var result = repository.create(request("ucware", "r-1", "t-1", "m-1"), D, ASSESSMENTS);
        assertThat(result.generations().get(0).resolution()).isEqualTo(WAITING);
        assertThat(result.generations().get(0).generation().generationId()).isEqualTo("partial-d");
        assertThat(result.generations().get(0).generation().availability())
                .isEqualTo(AudioSummaryGeneration.Availability.PARTIALLY_AVAILABLE);
        assertThat(result.generations().get(0).generation().status()).isEqualTo(AudioSummaryGeneration.Status.RUNNING);
        assertGenerationCounts(1, 1);
    }

    @Test
    void unavailableCompletedFileIsNotReusedEvenWhenItsFileReferenceAndExpiryAreValid() {
        seedGeneration("ucware", "revoked-d", D, "v2", "COMPLETED", "STORED", "file-d", 3600);
        jdbc.update("UPDATE message_audio_summary_generation SET availability = 'UNAVAILABLE'");
        var result = repository.create(request("ucware", "r-1", "t-1", "m-1"), D, ASSESSMENTS);
        assertThat(result.generations().get(0).resolution()).isEqualTo(CREATED);
        assertThat(result.generations().get(0).generation().attempt()).isEqualTo(2);
        assertThat(result.generations().get(0).generation().availability())
                .isEqualTo(AudioSummaryGeneration.Availability.NOT_READY);
        assertGenerationCounts(2, 1);
    }

    @Test
    void databaseRejectsUnknownAvailability() {
        repository.create(request("ucware", "r-1", "t-1", "m-1"), D, ASSESSMENTS);
        assertThatThrownBy(() -> jdbc.update("UPDATE message_audio_summary_generation SET availability = 'INVALID'"))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThat(jdbc.queryForObject("SELECT availability FROM message_audio_summary_generation", String.class))
                .isEqualTo("NOT_READY");
    }

    @Test
    void expiredCompletedResultCreatesNewAttemptAndPreservesPreviousFile() {
        seedGeneration("ucware", "expired-d", D, "v2", "COMPLETED", "STORED", "expired-file", -1);
        var result = repository.create(request("ucware", "r-1", "t-1", "m-1"), D, ASSESSMENTS);
        assertThat(result.generations().get(0).resolution()).isEqualTo(CREATED);
        assertThat(result.generations().get(0).generation().attempt()).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT file_ref FROM message_audio_summary_generation WHERE generation_id = 'expired-d'",
                String.class)).isEqualTo("expired-file");
        assertGenerationCounts(2, 1);
    }

    @Test
    void failedConversionCreatesNewAttemptAndRelinksExistingRequest() {
        var request = request("ucware", "r-1", "t-1", "m-1");
        var first = repository.create(request, D, ASSESSMENTS);
        jdbc.update("UPDATE message_audio_summary_generation SET status = 'FAILED', file_status = 'FAILED'");
        var retry = repository.create(request, D, ASSESSMENTS);
        assertThat(retry.created()).isFalse();
        assertThat(retry.generations().get(0).resolution()).isEqualTo(CREATED);
        assertThat(retry.generations().get(0).generation().attempt()).isEqualTo(2);
        assertThat(retry.generations().get(0).generation().generationId())
                .isNotEqualTo(first.generations().get(0).generation().generationId());
        assertThat(jdbc.queryForObject("SELECT generation_id FROM message_audio_summary_request_audio", String.class))
                .isEqualTo(retry.generations().get(0).generation().generationId());
        assertGenerationCounts(2, 1);
    }

    @Test
    void completedResultWithoutFileOrValidityIsNotReused() {
        seedGeneration("ucware", "incomplete-d", D, "v2", "COMPLETED", "STORED", null, 3600);
        var result = repository.create(request("ucware", "r-1", "t-1", "m-1"), D, ASSESSMENTS);
        assertThat(result.generations().get(0).resolution()).isEqualTo(CREATED);
        assertThat(result.generations().get(0).generation().attempt()).isEqualTo(2);
        jdbc.update("UPDATE message_audio_summary_generation SET status = 'COMPLETED', file_status = 'STORED', file_ref = 'file'");
        var retry = repository.create(request("ucware", "r-1", "t-1", "m-1"), D, ASSESSMENTS);
        assertThat(retry.generations().get(0).resolution()).isEqualTo(CREATED);
        assertThat(retry.generations().get(0).generation().attempt()).isEqualTo(3);
    }

    @Test
    void neverReusesAnotherTenantOrSpecification() {
        seedGeneration("other", "other-tenant", D, "v2", "COMPLETED", "STORED", "private-file", 3600);
        seedGeneration("ucware", "old-spec", D, "old", "COMPLETED", "STORED", "old-file", 3600);
        var result = repository.create(request("ucware", "r-1", "t-1", "m-1"), D, ASSESSMENTS);
        assertThat(result.generations().get(0).resolution()).isEqualTo(CREATED);
        assertThat(result.generations().get(0).generation().attempt()).isEqualTo(1);
        assertGenerationCounts(3, 1);
    }

    @Test
    void existingDetectedRequestWithoutGenerationIsRecovered() {
        var request = request("ucware", "r-1", "t-1", "m-1");
        repository.create(request, D, ASSESSMENTS);
        jdbc.update("DELETE FROM message_audio_summary_request_audio");
        jdbc.update("DELETE FROM message_audio_summary_generation");
        var recovered = repository.create(request, D, ASSESSMENTS);
        assertThat(recovered.created()).isFalse();
        assertThat(recovered.generations().get(0).resolution()).isEqualTo(CREATED);
        assertGenerationCounts(1, 1);
    }

    @Test
    void generationFailureRollsBackRequestRecipientsIdentityAndEarlierVoice() {
        jdbc.execute("ALTER TABLE message_audio_summary_generation ADD CONSTRAINT test_reject_s CHECK (voice_type <> 'S')");
        try {
            assertThatThrownBy(() -> repository.create(bothVoices(), A, bothAssessments()))
                    .isInstanceOfSatisfying(AudioSummaryRequestException.class,
                            ex -> assertThat(ex.reason()).isEqualTo(AudioSummaryRequestException.Reason.PERSISTENCE_UNAVAILABLE));
            assertCounts(0, 0, 0);
            assertGenerationCounts(0, 0);
        } finally {
            jdbc.execute("ALTER TABLE message_audio_summary_generation DROP CONSTRAINT test_reject_s");
        }
    }

    @Test
    void concurrentRetriesOfExistingFailedExecutionAllocateOnlyOneNewAttempt() throws Exception {
        var request = request("ucware", "r-1", "t-1", "m-1");
        repository.create(request, D, ASSESSMENTS);
        jdbc.update("UPDATE message_audio_summary_generation SET status = 'FAILED', file_status = 'FAILED'");
        int count = 6;
        var executor = Executors.newFixedThreadPool(count);
        var ready = new CountDownLatch(count);
        var start = new CountDownLatch(1);
        List<Future<CreationResult>> tasks = new ArrayList<>();
        try {
            for (int i = 0; i < count; i++) {
                tasks.add(executor.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) { throw new IllegalStateException("Start timed out"); }
                    return repository.create(request, D, ASSESSMENTS);
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<CreationResult> results = new ArrayList<>();
            for (var task : tasks) { results.add(task.get(15, TimeUnit.SECONDS)); }
            assertThat(results.stream().flatMap(r -> r.generations().stream())
                    .filter(g -> g.resolution() == CREATED).count()).isEqualTo(1);
            assertThat(results.stream().flatMap(r -> r.generations().stream())
                    .map(g -> g.generation().generationId()).distinct()).hasSize(1);
            assertThat(results).allSatisfy(r -> assertThat(r.generations().get(0).generation().attempt()).isEqualTo(2));
            assertGenerationCounts(2, 1);
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    private void seedGeneration(String tenantId, String id, AudioSummaryVoiceType type, String spec,
            String status, String fileStatus, String fileRef, Integer validSeconds) {
        var validUntil = validSeconds == null ? null
                : java.time.OffsetDateTime.ofInstant(repository.currentTime().plusSeconds(validSeconds), java.time.ZoneOffset.UTC);
        jdbc.update("""
                INSERT INTO message_audio_summary_generation
                    (tenant_id, generation_id, source_type, source_ref, voice_type, specification_version,
                     attempt, status, file_status, availability, file_ref, valid_until, audio_ref, generation_finished, result_synchronized)
                VALUES (?, ?, 'MESSAGE', 'm-1', ?, ?, 1, ?, ?, ?, ?, ?, ?, ?, ?)
                """, tenantId, id, type.name(), spec, status, fileStatus,
                status.equals("COMPLETED") ? "AVAILABLE" : "NOT_READY", fileRef, validUntil, fileRef,
                status.equals("COMPLETED"), status.equals("COMPLETED"));
    }

    private LabelTriggeredAudioSummaryRequest bothVoices() {
        return new LabelTriggeredAudioSummaryRequest("r-1", "t-1", "ucware", "LABEL_MATCHED",
                new SourceRef("MESSAGE", "m-1"), List.of(
                        new Recipient("user-1", D, List.of("label-1"), List.of("label-1")),
                        new Recipient("user-2", S, List.of("label-1"), List.of("label-1"))),
                NOW, NOW.plusSeconds(300), A);
    }

    private List<RecipientAssessment> bothAssessments() {
        return List.of(new RecipientAssessment("user-1", true, null), new RecipientAssessment("user-2", true, null));
    }

    private void assertGenerationCounts(int generations, int links) {
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_generation", Integer.class)).isEqualTo(generations);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_request_audio", Integer.class)).isEqualTo(links);
    }

    private void assertConflict(LabelTriggeredAudioSummaryRequest request) {
        assertThatThrownBy(() -> repository.create(request, D, ASSESSMENTS))
                .isInstanceOfSatisfying(AudioSummaryRequestException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(AudioSummaryRequestException.Reason.CONTRACT_CONFLICT));
    }

    private void assertCounts(int requests, int recipients, int identities) {
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_request", Integer.class)).isEqualTo(requests);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_recipient", Integer.class)).isEqualTo(recipients);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_identity", Integer.class)).isEqualTo(identities);
    }

    private LabelTriggeredAudioSummaryRequest request(String tenant, String requestId, String triggerId, String source) {
        return new LabelTriggeredAudioSummaryRequest(requestId, triggerId, tenant, "LABEL_MATCHED",
                new SourceRef("MESSAGE", source),
                List.of(new Recipient("user-1", D, List.of("label-1"), List.of("label-1"))),
                NOW, NOW.plusSeconds(300), D);
    }
}
