package com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.persistence;

import static com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryTextRepository.Resolution.*;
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
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryTextRepository.Acquisition;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryLifecycle.RecipientAssessment;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryVoiceType;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest.Recipient;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest.SourceRef;

@ActiveProfiles("test")
@JdbcTest
@Import({JdbcAudioSummaryTextRepository.class, JdbcAudioSummaryRepository.class,
        JdbcAudioSummaryTextRepositoryTests.Config.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class JdbcAudioSummaryTextRepositoryTests {

    private static final SourceRef SOURCE = new SourceRef("MESSAGE", "summary-message");

    @TestConfiguration(proxyBeanMethods = false)
    static class Config {
        @Bean ObjectMapper objectMapper() { return new ObjectMapper().findAndRegisterModules(); }
    }

    @Autowired JdbcAudioSummaryTextRepository repository;
    @Autowired JdbcAudioSummaryRepository audioRepository;
    @Autowired JdbcTemplate jdbc;

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM message_audio_summary_request");
        jdbc.update("DELETE FROM message_audio_summary_generation");
    }

    @Test
    void sharesQueuedAndRunningSummaryAcrossVoiceTypesAndReusesCompletedText() {
        accept("tenant-1", SOURCE);
        var first = acquire();
        assertThat(first.resolution()).isEqualTo(CREATED);
        assertThat(first.summary().attempt()).isEqualTo(1);
        assertThat(acquire().resolution()).isEqualTo(WAITING);
        assertThat(acquire().summary().summaryId()).isEqualTo(first.summary().summaryId());
        assertThat(repository.findReusable("tenant-1", SOURCE, "v1")).isEmpty();

        String id = first.summary().summaryId();
        assertThat(repository.start("tenant-1", id, "execution-1")).isTrue();
        assertThat(repository.start("tenant-1", id, "execution-2")).isFalse();
        assertThat(acquire().resolution()).isEqualTo(WAITING);
        assertThat(repository.complete("tenant-1", id, "execution-1", "공통 요약문", future())).isTrue();

        var reused = acquire();
        assertThat(reused.resolution()).isEqualTo(REUSED);
        assertThat(reused.summary().summaryId()).isEqualTo(id);
        assertThat(reused.summary().text()).isEqualTo("공통 요약문");
        assertThat(repository.findReusable("tenant-1", SOURCE, "v1")).contains(reused.summary());
        // A later audio failure must not invalidate the independently completed summary.
        assertThat(repository.fail("tenant-1", id, "execution-1")).isFalse();
        assertThat(acquire().resolution()).isEqualTo(REUSED);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_generation", Integer.class))
                .isEqualTo(2);
    }

    @Test
    void failedAttemptCreatesNewSummaryAndRejectsLateResults() {
        accept("tenant-1", SOURCE);
        String oldId = acquire().summary().summaryId();
        repository.start("tenant-1", oldId, "old-execution");
        assertThat(repository.fail("tenant-1", oldId, "old-execution")).isTrue();

        var retry = acquire();
        assertThat(retry.resolution()).isEqualTo(CREATED);
        assertThat(retry.summary().summaryId()).isNotEqualTo(oldId);
        assertThat(retry.summary().attempt()).isEqualTo(2);
        assertThat(repository.complete("tenant-1", oldId, "old-execution", "late", future())).isFalse();
        assertThat(acquire().summary()).isEqualTo(retry.summary());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_text", Integer.class)).isEqualTo(2);
    }

    @Test
    void expiredSummaryCreatesNewAttempt() {
        accept("tenant-1", SOURCE);
        String id = acquire().summary().summaryId();
        repository.start("tenant-1", id, "execution");
        repository.complete("tenant-1", id, "execution", "summary", future());
        jdbc.update("UPDATE message_audio_summary_text SET valid_until = DATEADD('SECOND', -1, CURRENT_TIMESTAMP)");

        assertThat(repository.findReusable("tenant-1", SOURCE, "v1")).isEmpty();
        assertThat(acquire().resolution()).isEqualTo(CREATED);
        assertThat(acquire().summary().attempt()).isEqualTo(2);
    }

    @Test
    void completionRequiresCorrectTenantExecutionAndContentAndCannotOverwriteResult() {
        accept("tenant-1", SOURCE);
        String id = acquire().summary().summaryId();
        assertThat(repository.complete("tenant-1", id, "execution", "early", future())).isFalse();
        repository.start("tenant-1", id, "execution");
        assertThat(repository.complete("other-tenant", id, "execution", "wrong", future())).isFalse();
        assertThat(repository.complete("tenant-1", id, "wrong-execution", "wrong", future())).isFalse();
        assertThat(repository.fail("tenant-1", id, "wrong-execution")).isFalse();
        assertThatIllegalArgumentException().isThrownBy(() ->
                repository.complete("tenant-1", id, "execution", "  ", future()));
        assertThatIllegalArgumentException().isThrownBy(() ->
                repository.complete("tenant-1", id, "execution", "summary", null));

        assertThat(repository.complete("tenant-1", id, "execution", "original", future())).isTrue();
        assertThat(repository.complete("tenant-1", id, "execution", "changed", future())).isFalse();
        assertThat(repository.findReusable("tenant-1", SOURCE, "v1").orElseThrow().text()).isEqualTo("original");
    }

    @Test
    void alreadyExpiredCompletionIsRecordedButDoesNotBlockNewAttempt() {
        accept("tenant-1", SOURCE);
        String id = acquire().summary().summaryId();
        repository.start("tenant-1", id, "execution");
        assertThat(repository.complete("tenant-1", id, "execution", "expired", Instant.EPOCH)).isTrue();
        assertThat(repository.findReusable("tenant-1", SOURCE, "v1")).isEmpty();
        var retry = acquire();
        assertThat(retry.resolution()).isEqualTo(CREATED);
        assertThat(retry.summary().attempt()).isEqualTo(2);
    }

    @Test
    void isolatesTenantSourceAndSummarySpecification() {
        accept("tenant-1", SOURCE);
        accept("tenant-2", SOURCE);
        SourceRef other = new SourceRef("MESSAGE", "other-message");
        accept("tenant-1", other);
        String first = acquire().summary().summaryId();
        assertThat(repository.acquire("tenant-2", SOURCE, "v1").summary().summaryId()).isNotEqualTo(first);
        assertThat(repository.acquire("tenant-1", other, "v1").summary().summaryId()).isNotEqualTo(first);
        var newSpecification = repository.acquire("tenant-1", SOURCE, "v2");
        assertThat(newSpecification.resolution()).isEqualTo(CREATED);
        assertThat(newSpecification.summary().attempt()).isEqualTo(1);
        assertThat(newSpecification.summary().summaryId()).isNotEqualTo(first);
    }

    @Test
    void concurrentAcquisitionsCreateOnlyOneAttemptIncludingAfterFailure() throws Exception {
        accept("tenant-1", SOURCE);
        assertConcurrentAcquisition();
        String id = acquire().summary().summaryId();
        repository.start("tenant-1", id, "execution");
        repository.fail("tenant-1", id, "execution");
        assertConcurrentAcquisition();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_text", Integer.class)).isEqualTo(2);
    }

    @Test
    void sourceMustHaveAnAcceptedRequest() {
        assertThatIllegalArgumentException().isThrownBy(this::acquire);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_text", Integer.class)).isZero();
    }

    private void assertConcurrentAcquisition() throws Exception {
        var executor = Executors.newFixedThreadPool(4);
        var ready = new CountDownLatch(4);
        var start = new CountDownLatch(1);
        try {
            List<Future<Acquisition>> futures = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    if (!start.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting for concurrent acquisitions");
                    }
                    return acquire();
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<Acquisition> results = new ArrayList<>();
            for (var future : futures) {
                results.add(future.get(10, TimeUnit.SECONDS));
            }
            assertThat(results.stream().filter(result -> result.resolution() == CREATED).count()).isEqualTo(1);
            assertThat(results.stream().filter(result -> result.resolution() == WAITING).count()).isEqualTo(3);
            assertThat(results.stream().map(result -> result.summary().summaryId()).distinct().count()).isEqualTo(1);
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    private Acquisition acquire() {
        return repository.acquire("tenant-1", SOURCE, "v1");
    }

    private void accept(String tenantId, SourceRef source) {
        Instant now = Instant.now();
        var recipients = List.of(
                new Recipient("user-d", AudioSummaryVoiceType.D, List.of("label"), List.of("label")),
                new Recipient("user-s", AudioSummaryVoiceType.S, List.of("label"), List.of("label")));
        var request = new LabelTriggeredAudioSummaryRequest("request-" + source.ref(), "trigger-" + source.ref(),
                tenantId, "LABEL_MATCHED", source, recipients, now, now.plusSeconds(300), AudioSummaryVoiceType.A);
        audioRepository.create(request, AudioSummaryVoiceType.A, List.of(
                new RecipientAssessment("user-d", true, null), new RecipientAssessment("user-s", true, null)));
    }

    private Instant future() {
        return Instant.now().plusSeconds(3600);
    }
}
