package com.ucware.ai_orchestrator.messageaudiosummary;

import static org.assertj.core.api.Assertions.*;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryExecutionService;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryExecutionGateway;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummarySourceQuery;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryExecutionResult;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryExecutionResult.Status;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryExecutionResult.Result;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryExecutionResult.UiPart;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryLifecycle.RecipientAssessment;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryVoiceType;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest.Recipient;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest.SourceRef;
import com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.async.AudioSummaryAfterCommitDispatcher;
import com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.config.AudioSummaryAiProperties;
import com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.persistence.JdbcAudioSummaryExecutionRepository;
import com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.persistence.JdbcAudioSummaryRepository;
import com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.persistence.JdbcAudioSummaryTextRepository;
import com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.scheduling.AudioSummaryExecutionWorker;

@ActiveProfiles("test")
@JdbcTest(properties = "omni-ai.message-audio-summary.enabled=true")
@Import({JdbcAudioSummaryRepository.class, JdbcAudioSummaryTextRepository.class,
        JdbcAudioSummaryExecutionRepository.class, AudioSummaryExecutionService.class,
        AudioSummaryAfterCommitDispatcher.class, AudioSummaryAfterCommitDispatchTests.Config.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AudioSummaryAfterCommitDispatchTests {
    private static final String TENANT = "ucware";
    private static final SourceRef SOURCE = new SourceRef("MESSAGE", "message-1");

    @TestConfiguration(proxyBeanMethods = false)
    static class Config {
        @Bean ObjectMapper objectMapper() { return new ObjectMapper().findAndRegisterModules(); }
        @Bean(name = "audioSummaryExecutor") ControlledExecutor executor() { return new ControlledExecutor(); }
        @Bean RecordingGateway gateway() { return new RecordingGateway(); }
        @Bean AudioSummarySourceQuery source() {
            return new AudioSummarySourceQuery() {
                @Override public Optional<SourceAccess> findMessage(String tenantId, String ref, List<String> recipients) {
                    return Optional.of(new SourceAccess(tenantId, ref, Set.copyOf(recipients)));
                }
                @Override public AudioSummaryExecutionGateway.Message findContent(String tenantId, String ref,
                        List<String> recipients) {
                    return new AudioSummaryExecutionGateway.Message(ref, "subject", "<p>body</p>",
                            AudioSummaryExecutionGateway.BodyFormat.HTML);
                }
            };
        }
    }

    static class ControlledExecutor implements Executor {
        final ArrayDeque<Runnable> tasks = new ArrayDeque<>();
        boolean reject;
        @Override public void execute(Runnable command) {
            if (reject) { throw new RejectedExecutionException("test saturation"); }
            tasks.add(command);
        }
        void drain() {
            while (!tasks.isEmpty()) { tasks.remove().run(); }
        }
    }

    static class RecordingGateway implements AudioSummaryExecutionGateway {
        final List<Command> commands = new ArrayList<>();
        @Override public AudioSummaryExecutionResult start(Command command) {
            commands.add(command);
            return new AudioSummaryExecutionResult(command.executionId(), Command.TASK_TYPE, 2,
                    Status.ACCEPTED, null, null);
        }
        @Override public AudioSummaryExecutionResult status(String tenantId, String executionId) {
            return new AudioSummaryExecutionResult(executionId, Command.TASK_TYPE, 2,
                    Status.RUNNING, null, null);
        }
    }

    @Autowired JdbcAudioSummaryRepository audio;
    @Autowired JdbcAudioSummaryExecutionRepository executions;
    @Autowired JdbcAudioSummaryTextRepository summaries;
    @Autowired AudioSummaryExecutionService service;
    @Autowired ControlledExecutor executor;
    @Autowired RecordingGateway gateway;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired JdbcTemplate jdbc;

    @AfterEach
    void cleanUp() {
        executor.tasks.clear();
        executor.reject = false;
        gateway.commands.clear();
        jdbc.update("DELETE FROM message_audio_summary_request");
        jdbc.update("DELETE FROM message_audio_summary_generation");
    }

    @Test
    void acceptanceSubmitsOnlyAfterOuterCommitAndExecutesWithoutScheduler() {
        new TransactionTemplate(transactionManager).executeWithoutResult(transaction -> {
            accept("message-1", AudioSummaryVoiceType.D);
            assertThat(executor.tasks).isEmpty();
            assertThat(gateway.commands).isEmpty();
        });
        assertThat(executor.tasks).hasSize(1);
        assertThat(status("message-1")).isEqualTo("QUEUED");
        executor.drain();
        assertThat(gateway.commands).hasSize(1);
        assertThat(status("message-1")).isEqualTo("RUNNING");
    }

    @Test
    void acceptanceRollbackDoesNotSubmitOrCallOmni() {
        new TransactionTemplate(transactionManager).executeWithoutResult(transaction -> {
            accept("message-1", AudioSummaryVoiceType.D);
            transaction.setRollbackOnly();
        });
        assertThat(executor.tasks).isEmpty();
        assertThat(gateway.commands).isEmpty();
        assertThat(executions.pending(10)).isEmpty();
    }

    @Test
    void rejectedSubmissionKeepsQueuedWorkForRecoveryScheduler() {
        executor.reject = true;
        assertThatCode(() -> accept("message-1", AudioSummaryVoiceType.D)).doesNotThrowAnyException();
        assertThat(executor.tasks).isEmpty();
        assertThat(status("message-1")).isEqualTo("QUEUED");
        recover();
        assertThat(gateway.commands).hasSize(1);
        assertThat(status("message-1")).isEqualTo("RUNNING");
    }

    @Test
    void mixedVoiceAcceptanceImmediatelyStartsOneAllExecution() {
        accept("message-1", AudioSummaryVoiceType.A);
        executor.drain();
        assertThat(gateway.commands).hasSize(1);
        assertThat(gateway.commands.get(0).input().voice().type()).isEqualTo(AudioSummaryVoiceType.A);
        assertThat(executions.pending(10)).isEmpty();
    }

    @Test
    void scriptRollbackLeavesNoPartsOrAdditionalDispatch() {
        accept("message-1", AudioSummaryVoiceType.A);
        executor.drain();
        var command = gateway.commands.get(0);
        new TransactionTemplate(transactionManager).executeWithoutResult(transaction -> {
            service.receive(TENANT, scriptResult(command));
            transaction.setRollbackOnly();
        });
        assertThat(executor.tasks).isEmpty();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_ui_part", Integer.class)).isZero();
        assertThat(gateway.commands).hasSize(1);
    }

    @Test
    void recoveryAndImmediateTaskUseSameGuardAndDoNotStartTwice() {
        accept("message-1", AudioSummaryVoiceType.D);
        assertThat(executor.tasks).hasSize(1);
        recover();
        executor.drain();
        assertThat(gateway.commands).hasSize(1);
    }

    @Test
    void immediateTaskIsScopedToItsSource() {
        accept("message-1", AudioSummaryVoiceType.D);
        accept("message-2", AudioSummaryVoiceType.D);
        executor.tasks.remove().run();
        assertThat(gateway.commands).hasSize(1);
        assertThat(status("message-1")).isEqualTo("RUNNING");
        assertThat(status("message-2")).isEqualTo("QUEUED");
    }

    private void accept(String source, AudioSummaryVoiceType type) {
        var recipients = type == AudioSummaryVoiceType.A
                ? List.of(recipient("user-d", AudioSummaryVoiceType.D), recipient("user-s", AudioSummaryVoiceType.S))
                : List.of(recipient("user-d", type));
        var request = new LabelTriggeredAudioSummaryRequest("request-" + source, "trigger-" + source, TENANT,
                "LABEL_MATCHED", new SourceRef("MESSAGE", source), recipients,
                Instant.now(), Instant.now().plusSeconds(300), type);
        audio.create(request, type, recipients.stream().map(r -> new RecipientAssessment(r.userId(), true, null)).toList());
    }

    private Recipient recipient(String id, AudioSummaryVoiceType type) {
        return new Recipient(id, type, List.of("label"), List.of("label"));
    }

    private AudioSummaryExecutionResult scriptResult(AudioSummaryExecutionGateway.Command command) {
        return new AudioSummaryExecutionResult(command.executionId(), AudioSummaryExecutionGateway.Command.TASK_TYPE, 2,
                Status.RUNNING, new Result("message-1", List.of(new UiPart(0, "summary")), List.of()), null);
    }

    private String status(String source) {
        return jdbc.queryForObject("SELECT status FROM message_audio_summary_generation WHERE source_ref = ?", String.class, source);
    }

    private void recover() {
        new AudioSummaryExecutionWorker(service, new AudioSummaryAiProperties(null, null, null, null, null, 20)).run();
    }
}
