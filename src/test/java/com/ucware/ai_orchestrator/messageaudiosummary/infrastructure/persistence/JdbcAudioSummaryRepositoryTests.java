package com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.persistence;

import static com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryVoiceType.D;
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
    void newIdentifiersReuseSourceAndRemainBoundToOriginalInput() {
        repository.create(request("ucware", "r-1", "t-1", "m-1"), D, ASSESSMENTS);
        var alias = request("ucware", "r-2", "t-2", "m-1");
        var result = repository.create(alias, D, ASSESSMENTS);
        assertThat(result.created()).isFalse();
        assertThat(result.lifecycle().request().requestId()).isEqualTo("r-1");
        assertThat(repository.create(alias, D, ASSESSMENTS).created()).isFalse();
        assertConflict(request("ucware", "r-2", "t-2", "m-2"));
        assertCounts(1, 1, 2);
    }

    @Test
    void sameRequestOrTriggerWithDifferentInputIsConflict() {
        repository.create(request("ucware", "r-1", "t-1", "m-1"), D, ASSESSMENTS);
        assertConflict(request("ucware", "r-1", "t-1", "m-2"));
        assertConflict(request("ucware", "r-1", "t-2", "m-1"));
        assertConflict(request("ucware", "r-2", "t-1", "m-1"));
        var changedTime = new LabelTriggeredAudioSummaryRequest("r-1", "t-1", "ucware", "LABEL_MATCHED",
                new SourceRef("MESSAGE", "m-1"), request("ucware", "r-1", "t-1", "m-1").recipients(),
                NOW.plusSeconds(1), NOW.plusSeconds(300), D);
        assertConflict(changedTime);
        assertCounts(1, 1, 1);
    }

    @Test
    void differentLabelSnapshotForSameSourceIsConflict() {
        repository.create(request("ucware", "r-1", "t-1", "m-1"), D, ASSESSMENTS);
        var changedLabels = new LabelTriggeredAudioSummaryRequest("r-2", "t-2", "ucware", "LABEL_MATCHED",
                new SourceRef("MESSAGE", "m-1"),
                List.of(new Recipient("user-1", D, List.of("other"), List.of("other"))),
                NOW, NOW.plusSeconds(300), D);
        assertConflict(changedLabels);
        assertCounts(1, 1, 1);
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
    void concurrentSourceDuplicatesCreateOneLifecycleAndBindAllIdentities() throws Exception {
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
            assertThat(results.stream().filter(CreationResult::created).count()).isEqualTo(1);
            assertThat(results.stream().map(r -> r.lifecycle().request().requestId()).distinct()).hasSize(1);
            assertCounts(1, 1, count);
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
