package com.ucware.ai_orchestrator.messageaudiosummary;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpServer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.ucware.ai_orchestrator.global.infrastructure.http.ServiceApiKeyProperties;
import com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryExecutionService;
import com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryRequestException;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryExecutionGateway;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryExecutionGateway.Command;
import com.ucware.ai_orchestrator.messageaudiosummary.controller.AudioSummaryExecutionResultController;
import com.ucware.ai_orchestrator.messageaudiosummary.controller.MessageAudioSummaryExceptionHandler;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryExecutionResult;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryExecutionResult.Audio;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryExecutionResult.Status;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryExecutionResult.Result;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryExecutionResult.UiPart;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryExecutionResult.Chunk;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryLifecycle.RecipientAssessment;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryVoiceType;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest.Recipient;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest.SourceRef;
import com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.client.OmniAiAudioSummaryClient;
import com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.client.WebSocketServiceAudioSummarySourceQuery;
import com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.config.AudioSummaryAiProperties;
import com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.config.AudioSummaryQueryProperties;
import com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.persistence.JdbcAudioSummaryExecutionRepository;
import com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.persistence.JdbcAudioSummaryRepository;
import com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.persistence.JdbcAudioSummaryTextRepository;

@ActiveProfiles("test")
@JdbcTest
@Import({JdbcAudioSummaryRepository.class, JdbcAudioSummaryTextRepository.class,
        JdbcAudioSummaryExecutionRepository.class, AudioSummaryOmniIntegrationTests.Config.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AudioSummaryOmniIntegrationTests {
    private static final String TENANT = "ucware";
    private static final SourceRef SOURCE = new SourceRef("MESSAGE", "message-1");
    private static final String CALLBACK = "/api/v1/message-audio-summaries/execution-results";

    @TestConfiguration(proxyBeanMethods = false)
    static class Config {
        @Bean ObjectMapper objectMapper() {
            return new ObjectMapper().findAndRegisterModules()
                    .disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        }
    }

    @Autowired JdbcAudioSummaryRepository audio;
    @Autowired JdbcAudioSummaryTextRepository summaries;
    @Autowired JdbcAudioSummaryExecutionRepository executions;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper mapper;
    private HttpServer server;
    private OmniAiAudioSummaryClient client;
    private AudioSummaryExecutionService service;
    private WebSocketServiceAudioSummarySourceQuery source;
    private MockMvc mvc;
    private final List<JsonNode> starts = new CopyOnWriteArrayList<>();
    private final List<String> aiKeys = new CopyOnWriteArrayList<>();
    private final List<String> tenants = new CopyOnWriteArrayList<>();
    private final AtomicInteger ownerCalls = new AtomicInteger();
    private volatile int startStatus = 202;
    private volatile boolean mismatch;
    private volatile boolean missingBody;
    private volatile long startDelayMillis;
    private volatile AudioSummaryExecutionResult statusResult;
    private volatile int statusCode;
    private final AtomicInteger statusCalls = new AtomicInteger();

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/rest/his_note", exchange -> {
            ownerCalls.incrementAndGet();
            var request = mapper.readTree(exchange.getRequestBody());
            assertThat(request.path("sqlName").asText()).isEqualTo("MSG_INFO");
            var row = mapper.createObjectNode().put("msg_key", "message-1")
                    .put("msg_recv_ids", "user-d|user-s").put("retrieved_flag", "N").put("msg_subject", "제목");
            if (!missingBody) { row.put("msg_srh_contents", "<p>복호화된 본문</p>"); }
            row.put("msg_content", "encrypted-value-must-not-be-used");
            var response = mapper.createObjectNode().put("result_code", "100");
            response.putArray("data").add(row);
            byte[] bytes = mapper.writeValueAsBytes(response);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.createContext("/ai/v1/message-audio-summary/generate", exchange -> {
            var request = mapper.readTree(exchange.getRequestBody());
            starts.add(request);
            aiKeys.add(exchange.getRequestHeaders().getFirst("X-Test-AI-Key"));
            tenants.add(exchange.getRequestHeaders().getFirst("X-Tenant-Id"));
            if (startDelayMillis > 0) {
                try { Thread.sleep(startDelayMillis); }
                catch (InterruptedException exception) { Thread.currentThread().interrupt(); }
            }
            var response = new AudioSummaryExecutionResult(mismatch ? "other-execution" : request.path("execution_id").asText(),
                    Command.TASK_TYPE, 2, Status.ACCEPTED, null, null);
            byte[] bytes = startStatus >= 400 ? "upstream error".getBytes(StandardCharsets.UTF_8)
                    : mapper.writeValueAsBytes(response);
            exchange.sendResponseHeaders(startStatus, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.createContext("/ai/v1/message-audio-summary/executions/", exchange -> {
            statusCalls.incrementAndGet();
            if (statusCode != 0) {
                exchange.sendResponseHeaders(statusCode, -1);
                exchange.close();
                return;
            }
            byte[] bytes = statusResult == null ? new byte[0] : mapper.writeValueAsBytes(statusResult);
            exchange.sendResponseHeaders(statusResult == null ? 404 : 200, statusResult == null ? -1 : bytes.length);
            if (bytes.length > 0) { exchange.getResponseBody().write(bytes); }
            exchange.close();
        });
        server.start();
        URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        var keys = new ServiceApiKeyProperties(null, new ServiceApiKeyProperties.ApiKey("X-Test-AI-Key", "test-only-key"));
        client = new OmniAiAudioSummaryClient(new AudioSummaryAiProperties(base, null, null,
                Duration.ofSeconds(1), Duration.ofSeconds(1), 10), mapper, keys);
        source = new WebSocketServiceAudioSummarySourceQuery(new AudioSummaryQueryProperties(base, null, TENANT,
                Duration.ofSeconds(1), Duration.ofSeconds(1)), mapper, keys);
        service = new AudioSummaryExecutionService(executions, source, client, 10);
        mvc = MockMvcBuilders.standaloneSetup(new AudioSummaryExecutionResultController(service))
                .setControllerAdvice(new MessageAudioSummaryExceptionHandler()).addPlaceholderValue("api.version", "v1").build();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
        jdbc.update("DELETE FROM message_audio_summary_request");
        jdbc.update("DELETE FROM message_audio_summary_generation");
    }

    private static final Instant EXPIRY = Instant.parse("2099-01-01T00:00:00Z");
    private static final List<UiPart> SCRIPT = List.of(new UiPart(0, "API 테스트를 오후 3시까지 완료해 주세요."),
            new UiPart(1, "테스트 결과를 회신해 주세요."));

    @Test
    void mixedVoicesUseOneAllRequestAndStoreScriptAndEachChunkSeparately() throws Exception {
        Command c = start(AudioSummaryVoiceType.A);
        assertThat(c.input().type()).isEqualTo("MESSAGE");
        assertThat(c.input().voice().type()).isEqualTo(AudioSummaryVoiceType.A);
        assertThat(c.input().message().messageRef()).isEqualTo(SOURCE.ref());
        assertThat(starts.get(0).path("input").path("message").path("message_ref").asText()).isEqualTo(SOURCE.ref());
        assertThat(c.input().message().body()).isEqualTo("<p>복호화된 본문</p>");
        assertThat(c.input().message().bodyFormat()).isEqualTo(AudioSummaryExecutionGateway.BodyFormat.HTML);
        assertThat(starts.get(0).path("input").path("audio_options").path("format").asText()).isEqualTo("wav");
        assertThat(starts.get(0).path("input").has("request_id")).isTrue();
        assertThat(starts.get(0).path("input").has("recipients")).isFalse();
        assertThat(starts.get(0).path("input").path("voice").has("profile_ref")).isFalse();
        assertThat(aiKeys).containsExactly("test-only-key");
        assertThat(tenants).containsExactly(TENANT);
        callback(result(c, Status.RUNNING, SCRIPT, List.of()), "SCRIPT_READY").andExpect(status().isOk());
        complete(c, AudioSummaryVoiceType.D, AudioSummaryVoiceType.S).andExpect(status().isOk());
        assertThat(count("message_audio_summary_execution")).isEqualTo(1);
        assertThat(count("message_audio_summary_ui_part")).isEqualTo(2);
        assertThat(count("message_audio_summary_audio_chunk")).isEqualTo(4);
        assertThat(count("message_audio_summary_text")).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_generation WHERE availability='AVAILABLE' AND file_ref IS NULL", Integer.class)).isEqualTo(2);
        assertThat(audio.create(request(AudioSummaryVoiceType.A), AudioSummaryVoiceType.A, assessments()).generations())
                .allSatisfy(g -> assertThat(g.resolution().name()).isEqualTo("REUSED"));
        service.dispatchPending(10);
        assertThat(starts).hasSize(1);
    }

    @Test
    void duplicateAndReorderedChunksBecomePlayableOnlyWithScriptAndContinuousPrefix() throws Exception {
        Command c = start(AudioSummaryVoiceType.D);
        var second = result(c, Status.RUNNING, List.of(), List.of(voice(AudioSummaryVoiceType.D, Status.RUNNING, 1)));
        callback(second, "PART_READY").andExpect(status().isOk()).andExpect(jsonPath("$.applied").value(true));
        callback(second, "PART_READY").andExpect(status().isOk()).andExpect(jsonPath("$.applied").value(false));
        assertThat(availability("D")).isEqualTo("NOT_READY");
        callback(result(c, Status.RUNNING, SCRIPT, List.of()), "SCRIPT_READY").andExpect(status().isOk());
        assertThat(availability("D")).isEqualTo("NOT_READY");
        callback(result(c, Status.RUNNING, List.of(), List.of(voice(AudioSummaryVoiceType.D, Status.RUNNING, 0))), "PART_READY")
                .andExpect(status().isOk());
        assertThat(availability("D")).isEqualTo("PARTIALLY_AVAILABLE");
        assertThat(generationStatus()).isEqualTo("RUNNING");
        complete(c, AudioSummaryVoiceType.D).andExpect(status().isOk());
        assertThat(availability("D")).isEqualTo("AVAILABLE");
        assertThat(count("message_audio_summary_audio_chunk")).isEqualTo(2);
    }

    @Test
    void scriptArrivingAfterFirstChunkUpdatesAvailabilityWithoutAnotherAudioEvent() throws Exception {
        Command c = start(AudioSummaryVoiceType.D);
        callback(result(c, Status.RUNNING, List.of(), List.of(voice(AudioSummaryVoiceType.D, Status.RUNNING, 0))), "PART_READY")
                .andExpect(status().isOk());
        assertThat(availability("D")).isEqualTo("NOT_READY");
        callback(result(c, Status.RUNNING, SCRIPT, List.of()), "SCRIPT_READY").andExpect(status().isOk());
        assertThat(availability("D")).isEqualTo("PARTIALLY_AVAILABLE");
    }

    @Test
    void completedDefaultSurvivesSenderFailureAndOnlySenderIsRetried() throws Exception {
        Command c = start(AudioSummaryVoiceType.A);
        var d = voice(AudioSummaryVoiceType.D, Status.SUCCEEDED, 0, 1);
        callback(result(c, Status.RUNNING, SCRIPT, List.of(d)), "PART_READY").andExpect(status().isOk());
        var s = new Audio(AudioSummaryVoiceType.S, AudioSummaryVoiceType.S, "audio-S", Status.FAILED, List.of(), null, "TTS_FAILED");
        callback(new AudioSummaryExecutionResult(c.executionId(), Command.TASK_TYPE, 2, Status.FAILED,
                new Result(SOURCE.ref(), SCRIPT, List.of(d, s)), "S_FAILED"), "FAILED").andExpect(status().isOk());
        assertThat(availability("D")).isEqualTo("AVAILABLE");
        assertThat(availability("S")).isEqualTo("UNAVAILABLE");
        accept(AudioSummaryVoiceType.A);
        service.dispatchPending(10);
        assertThat(starts).hasSize(2);
        assertThat(command(starts.get(1)).input().voice().type()).isEqualTo(AudioSummaryVoiceType.S);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_generation WHERE voice_type='D'", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_generation WHERE voice_type='S'", Integer.class)).isEqualTo(2);
        // New attempt must not reuse a prior attempt's logical audio identifier.
        var retry = command(starts.get(1));
        problem(callbackBody(result(retry, Status.RUNNING, SCRIPT, List.of(voice(AudioSummaryVoiceType.S, Status.RUNNING, 0))), "PART_READY"), 409, "Conflict");
    }

    @Test
    void cancelledExecutionPreservesSuccessfulVoiceAndMakesUnfinishedVoiceUnavailable() throws Exception {
        Command c = start(AudioSummaryVoiceType.A);
        callback(result(c, Status.RUNNING, SCRIPT, List.of(voice(AudioSummaryVoiceType.D, Status.SUCCEEDED, 0, 1))), "PART_READY")
                .andExpect(status().isOk());
        callback(new AudioSummaryExecutionResult(c.executionId(), Command.TASK_TYPE, 2, Status.CANCELLED, null, null), "CANCELLED")
                .andExpect(status().isOk());
        assertThat(availability("D")).isEqualTo("AVAILABLE");
        assertThat(availability("S")).isEqualTo("UNAVAILABLE");
        assertThat(jdbc.queryForObject("SELECT status FROM message_audio_summary_execution_audio WHERE requested_voice_type='S'", String.class)).isEqualTo("CANCELLED");
    }

    @Test
    void cachedDefaultAndExpiredSenderRequestOnlySender() throws Exception {
        Command c = start(AudioSummaryVoiceType.A);
        complete(c, AudioSummaryVoiceType.D, AudioSummaryVoiceType.S).andExpect(status().isOk());
        jdbc.update("UPDATE message_audio_summary_generation SET valid_until = ? WHERE voice_type='S'", java.sql.Timestamp.from(Instant.parse("2000-01-01T00:00:00Z")));
        accept(AudioSummaryVoiceType.A);
        service.dispatchPending(10);
        assertThat(starts).hasSize(2);
        assertThat(command(starts.get(1)).input().voice().type()).isEqualTo(AudioSummaryVoiceType.S);
    }

    @Test
    void runningDefaultIsExcludedFromNewSenderExecution() {
        accept(AudioSummaryVoiceType.A);
        jdbc.update("UPDATE message_audio_summary_generation SET status='RUNNING', omni_execution_id='existing-default' WHERE voice_type='D'");
        service.dispatchPending(10);
        assertThat(starts).hasSize(1);
        assertThat(command(starts.get(0)).input().voice().type()).isEqualTo(AudioSummaryVoiceType.S);
    }

    @Test
    void incompleteTerminalSnapshotRollsBackAndPollingRepairsAllResults() throws Exception {
        Command c = start(AudioSummaryVoiceType.D);
        problem(callbackBody(result(c, Status.SUCCEEDED, SCRIPT, List.of(voice(AudioSummaryVoiceType.D, Status.SUCCEEDED, 0))), "COMPLETED"), 409, "Conflict");
        assertThat(generationStatus()).isEqualTo("RUNNING");
        assertThat(count("message_audio_summary_audio_chunk")).isZero();
        statusResult = result(c, Status.SUCCEEDED, SCRIPT, List.of(voice(AudioSummaryVoiceType.D, Status.SUCCEEDED, 0, 1)));
        makePollDue(); service.reconcile(10);
        assertThat(availability("D")).isEqualTo("AVAILABLE");
        assertThat(generationStatus()).isEqualTo("COMPLETED");
    }

    @Test
    void allExecutionCannotFinishWithOnlyOneVoiceSnapshot() throws Exception {
        Command c = start(AudioSummaryVoiceType.A);
        problem(callbackBody(result(c, Status.SUCCEEDED, SCRIPT, List.of(voice(AudioSummaryVoiceType.D, Status.SUCCEEDED, 0, 1))), "COMPLETED"), 409, "Conflict");
        assertThat(count("message_audio_summary_ui_part")).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_generation WHERE status='RUNNING'", Integer.class)).isEqualTo(2);
    }

    @Test
    void immutableScriptAndChunkConflictsCannotOverwriteSavedParts() throws Exception {
        Command c = start(AudioSummaryVoiceType.D);
        callback(result(c, Status.RUNNING, SCRIPT, List.of(voice(AudioSummaryVoiceType.D, Status.RUNNING, 0))), "PART_READY")
                .andExpect(status().isOk());
        var changedScript = result(c, Status.RUNNING, List.of(new UiPart(0, "다른 내용")), List.of());
        problem(callbackBody(changedScript, "SCRIPT_READY"), 409, "Conflict");
        var changed = callbackBody(result(c, Status.RUNNING, List.of(), List.of(voice(AudioSummaryVoiceType.D, Status.RUNNING, 0))), "PART_READY");
        ((ObjectNode)changed.path("result").path("audio").get(0).path("chunks").get(0)).put("chunkRef", "different-file");
        problem(changed, 409, "Conflict");
        assertThat(jdbc.queryForObject("SELECT ui_text FROM message_audio_summary_ui_part WHERE chunk_index=0", String.class)).isEqualTo(SCRIPT.get(0).uiText());
        assertThat(jdbc.queryForObject("SELECT chunk_ref FROM message_audio_summary_audio_chunk", String.class)).isEqualTo("file-D-0");
    }

    @Test
    void lateEventsFromFinishedAttemptDoNotOverwriteRetry() throws Exception {
        Command old = start(AudioSummaryVoiceType.D);
        callback(new AudioSummaryExecutionResult(old.executionId(), Command.TASK_TYPE, 2, Status.FAILED, null, "TTS_FAILED"), "FAILED")
                .andExpect(status().isOk());
        accept(AudioSummaryVoiceType.D); service.dispatchPending(10);
        Command retry = command(starts.get(1));
        assertThat(retry.executionId()).isNotEqualTo(old.executionId());
        complete(old, AudioSummaryVoiceType.D).andExpect(status().isOk()).andExpect(jsonPath("$.applied").value(false));
        assertThat(count("message_audio_summary_audio_chunk")).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM message_audio_summary_generation WHERE omni_execution_id=?", String.class, retry.executionId())).isEqualTo("RUNNING");
    }

    @Test
    void uncertainStartResendsSameExecutionAndImmutableInputAfterNotFound() {
        startStatus = 500;
        Command c = start(AudioSummaryVoiceType.A);
        JsonNode original = starts.get(0).deepCopy();
        int calls = ownerCalls.get();
        startStatus = 202; makePollDue(); service.reconcile(10);
        assertThat(starts).hasSize(2);
        assertThat(starts.get(1)).isEqualTo(original);
        assertThat(ownerCalls.get()).isEqualTo(calls);
        assertThat(count("message_audio_summary_execution")).isEqualTo(1);
        assertThat(c.input().voice().type()).isEqualTo(AudioSummaryVoiceType.A);
    }

    @Test
    void runningPollsStopAtTenAndLateCompletionCannotReopenFailure() throws Exception {
        Command c = start(AudioSummaryVoiceType.A);
        statusResult = result(c, Status.RUNNING, SCRIPT, List.of());
        service.reconcile(10);
        assertThat(statusCalls.get()).isZero();
        for (int attempt = 1; attempt <= 10; attempt++) {
            makePollDue(); service.reconcile(10);
            assertThat(jdbc.queryForObject("SELECT poll_attempts FROM message_audio_summary_execution", Integer.class))
                    .isEqualTo(attempt);
            if (attempt < 10) {
                assertThat(executionStatus()).isEqualTo("RUNNING");
                service.reconcile(10);
                assertThat(statusCalls.get()).isEqualTo(attempt);
            }
        }
        assertThat(executionStatus()).isEqualTo("FAILED");
        assertThat(jdbc.queryForList("SELECT failure_reason FROM message_audio_summary_execution_audio", String.class))
                .containsExactly("AI_POLL_ATTEMPTS_EXHAUSTED", "AI_POLL_ATTEMPTS_EXHAUSTED");
        assertThat(jdbc.queryForList("SELECT status FROM message_audio_summary_generation", String.class))
                .containsExactly("FAILED", "FAILED");
        makePollDue(); service.reconcile(10);
        assertThat(statusCalls.get()).isEqualTo(10);
        complete(c, AudioSummaryVoiceType.D, AudioSummaryVoiceType.S)
                .andExpect(status().isOk()).andExpect(jsonPath("$.applied").value(false));
        assertThat(executionStatus()).isEqualTo("FAILED");
    }

    @Test
    void successOnLastAllowedPollWinsOverExhaustion() {
        Command c = start(AudioSummaryVoiceType.D);
        jdbc.update("UPDATE message_audio_summary_execution SET poll_attempts = 9");
        statusResult = result(c, Status.SUCCEEDED, SCRIPT,
                List.of(voice(AudioSummaryVoiceType.D, Status.SUCCEEDED, 0, 1)));
        makePollDue(); service.reconcile(10);
        assertThat(executionStatus()).isEqualTo("SUCCEEDED");
        assertThat(availability("D")).isEqualTo("AVAILABLE");
    }

    @Test
    void failedStatusQueriesConsumeAttemptsAcrossServiceRestarts() {
        start(AudioSummaryVoiceType.D);
        statusCode = 503;
        for (int attempt = 0; attempt < 10; attempt++) {
            makePollDue();
            new AudioSummaryExecutionService(executions, source, client, 10).reconcile(10);
        }
        assertThat(statusCalls.get()).isEqualTo(10);
        assertThat(executionStatus()).isEqualTo("FAILED");
        assertThat(generationStatus()).isEqualTo("FAILED");
    }

    @Test
    void notFoundResendsAreAlsoBounded() {
        start(AudioSummaryVoiceType.D);
        for (int attempt = 0; attempt < 10; attempt++) { makePollDue(); service.reconcile(10); }
        assertThat(starts).hasSize(11); // Initial start plus ten same-ID resends.
        assertThat(starts).allSatisfy(value -> assertThat(value).isEqualTo(starts.get(0)));
        assertThat(executionStatus()).isEqualTo("FAILED");
        makePollDue(); service.reconcile(10);
        assertThat(starts).hasSize(11);
    }

    @Test
    void exhaustionPreservesCompletedVoiceAndFailsOnlyUnfinishedVoice() throws Exception {
        Command c = start(AudioSummaryVoiceType.A);
        callback(result(c, Status.RUNNING, SCRIPT, List.of(voice(AudioSummaryVoiceType.D, Status.SUCCEEDED, 0, 1))),
                "PART_READY").andExpect(status().isOk());
        jdbc.update("UPDATE message_audio_summary_execution SET poll_attempts = 9");
        statusResult = result(c, Status.RUNNING, SCRIPT, List.of());
        makePollDue(); service.reconcile(10);
        assertThat(executionStatus()).isEqualTo("FAILED");
        assertThat(availability("D")).isEqualTo("AVAILABLE");
        assertThat(availability("S")).isEqualTo("UNAVAILABLE");
        assertThat(jdbc.queryForObject("SELECT status FROM message_audio_summary_generation WHERE voice_type='D'", String.class))
                .isEqualTo("COMPLETED");
    }

    @Test
    void exhaustedAttemptInterruptedByRestartIsFinalizedWithoutAnotherQuery() {
        start(AudioSummaryVoiceType.D);
        jdbc.update("UPDATE message_audio_summary_execution SET poll_attempts = 10");
        makePollDue(); service.reconcile(10);
        assertThat(executionStatus()).isEqualTo("FAILED");
        assertThat(statusCalls.get()).isZero();
    }

    @Test
    void completedVoicesWithoutExecutionCompletionArePreservedAtLimit() throws Exception {
        Command c = start(AudioSummaryVoiceType.D);
        callback(result(c, Status.RUNNING, SCRIPT, List.of(voice(AudioSummaryVoiceType.D, Status.SUCCEEDED, 0, 1))),
                "PART_READY").andExpect(status().isOk());
        jdbc.update("UPDATE message_audio_summary_execution SET poll_attempts = 9");
        statusCode = 503;
        makePollDue(); service.reconcile(10);
        assertThat(executionStatus()).isEqualTo("SUCCEEDED");
        assertThat(availability("D")).isEqualTo("AVAILABLE");
    }

    @Test
    void onlyOneWorkerCanBeginTheSameDuePoll() throws Exception {
        Command c = start(AudioSummaryVoiceType.D);
        makePollDue();
        var pool = Executors.newFixedThreadPool(2);
        var ready = new CountDownLatch(1);
        try {
            var first = pool.submit(() -> { ready.await(); return executions.beginPoll(TENANT, c.executionId(), 10); });
            var second = pool.submit(() -> { ready.await(); return executions.beginPoll(TENANT, c.executionId(), 10); });
            ready.countDown();
            assertThat(List.of(first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
            assertThat(jdbc.queryForObject("SELECT poll_attempts FROM message_audio_summary_execution", Integer.class)).isEqualTo(1);
        } finally { pool.shutdownNow(); }
    }

    private String executionStatus() {
        return jdbc.queryForObject("SELECT status FROM message_audio_summary_execution", String.class);
    }

    @Test
    void timeoutKeepsBothGenerationsInOneRecoverableExecution() {
        accept(AudioSummaryVoiceType.A); startDelayMillis = 250;
        URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        var timedClient = new OmniAiAudioSummaryClient(new AudioSummaryAiProperties(base, null, null,
                Duration.ofSeconds(1), Duration.ofMillis(100), 10), mapper, new ServiceApiKeyProperties(null, null));
        new AudioSummaryExecutionService(executions, source, timedClient, 10).dispatchPending(10);
        assertThat(count("message_audio_summary_execution")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_generation WHERE status='RUNNING'", Integer.class)).isEqualTo(2);
    }

    @Test
    void requestRejectionFailsBothVoicesButCorrelationMismatchStaysUncertain() {
        startStatus = 422; start(AudioSummaryVoiceType.A);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_generation WHERE status='FAILED'", Integer.class)).isEqualTo(2);
        accept(AudioSummaryVoiceType.A); startStatus = 202; mismatch = true; service.dispatchPending(10);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_generation WHERE status='RUNNING'", Integer.class)).isEqualTo(2);
    }

    @Test
    void missingPlainBodyNeverSendsEncryptedContent() {
        accept(AudioSummaryVoiceType.D); missingBody = true; service.dispatchPending(10);
        assertThat(starts).isEmpty();
        assertThat(generationStatus()).isEqualTo("QUEUED");
    }

    @Test
    void concurrentVoiceWorkersClaimOneAllExecution() throws Exception {
        accept(AudioSummaryVoiceType.A);
        var pending = executions.pending(10);
        var message = source.findContent(TENANT, SOURCE.ref(), List.of("user-d", "user-s"));
        var pool = Executors.newFixedThreadPool(2); var latch = new CountDownLatch(1);
        try {
            var a = pool.submit(() -> { latch.await(); return executions.prepare(pending.get(0), message); });
            var b = pool.submit(() -> { latch.await(); return executions.prepare(pending.get(1), message); });
            latch.countDown();
            var results = List.of(a.get(5, TimeUnit.SECONDS), b.get(5, TimeUnit.SECONDS));
            assertThat(results.stream().filter(java.util.Optional::isPresent)).hasSize(1);
            assertThat(results.stream().flatMap(java.util.Optional::stream).findFirst().orElseThrow().input().voice().type()).isEqualTo(AudioSummaryVoiceType.A);
            assertThat(count("message_audio_summary_execution")).isEqualTo(1);
            assertThat(executions.pending(10)).isEmpty();
        } finally { latch.countDown(); pool.shutdownNow(); }
    }

    @Test
    void workersShareOneExecutionAcrossIndependentRequestsAndPendingRowsAreNotDuplicated() throws Exception {
        accept(AudioSummaryVoiceType.A);
        var original = request(AudioSummaryVoiceType.A);
        var second = new LabelTriggeredAudioSummaryRequest("2222", "trigger-2222", TENANT, "LABEL_MATCHED", SOURCE,
                original.recipients(), original.occurredAt(), original.expiresAt(), AudioSummaryVoiceType.A);
        audio.create(second, AudioSummaryVoiceType.A, assessments());
        var pending = executions.pending(10);
        assertThat(pending).hasSize(2);
        assertThat(pending).extracting(p -> p.generationId()).doesNotHaveDuplicates();
        var message = source.findContent(TENANT, SOURCE.ref(), List.of("user-d", "user-s"));
        var pool = Executors.newFixedThreadPool(2);
        var latch = new CountDownLatch(1);
        try {
            var first = pool.submit(() -> { latch.await(); return executions.prepare(pending.get(0), message); });
            var other = pool.submit(() -> { latch.await(); return executions.prepare(pending.get(1), message); });
            latch.countDown();
            var results = List.of(first.get(5, TimeUnit.SECONDS), other.get(5, TimeUnit.SECONDS));
            assertThat(results.stream().filter(java.util.Optional::isPresent)).hasSize(1);
            assertThat(count("message_audio_summary_execution")).isEqualTo(1);
            assertThat(count("message_audio_summary_generation")).isEqualTo(2);
            assertThat(count("message_audio_summary_request_audio")).isEqualTo(4);
        } finally {
            latch.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void expiredChunkCannotMakeGenerationAvailable() throws Exception {
        Command c = start(AudioSummaryVoiceType.D);
        var audio = voice(AudioSummaryVoiceType.D, Status.RUNNING, 0);
        var expired = new Chunk(0, "file-D-0", "wav", 500, 100, Instant.parse("2000-01-01T00:00:00Z"));
        callback(result(c, Status.RUNNING, SCRIPT, List.of(new Audio(audio.requestedVoiceType(), audio.voiceType(),
                audio.audioRef(), Status.RUNNING, List.of(expired), null, null))), "PART_READY").andExpect(status().isOk());
        assertThat(availability("D")).isEqualTo("NOT_READY");
    }

    @Test
    void duplicateNanosecondExpiryIsNormalizedToDatabasePrecision() throws Exception {
        Command c = start(AudioSummaryVoiceType.D);
        var chunk = new Chunk(0, "file-D-0", "wav", 500, 100, Instant.parse("2099-01-01T00:00:00.123456789Z"));
        var voice = new Audio(AudioSummaryVoiceType.D, AudioSummaryVoiceType.D, "audio-D", Status.RUNNING, List.of(chunk), null, null);
        var event = result(c, Status.RUNNING, SCRIPT, List.of(voice));
        callback(event, "PART_READY").andExpect(status().isOk()).andExpect(jsonPath("$.applied").value(true));
        callback(event, "PART_READY").andExpect(status().isOk()).andExpect(jsonPath("$.applied").value(false));
    }

    @Test
    void finalSnapshotMustIncludeAlreadyCompletedVoiceChunksAndScript() throws Exception {
        Command c = start(AudioSummaryVoiceType.D);
        callback(result(c, Status.RUNNING, SCRIPT, List.of(voice(AudioSummaryVoiceType.D, Status.SUCCEEDED, 0, 1))), "PART_READY")
                .andExpect(status().isOk());
        problem(callbackBody(result(c, Status.SUCCEEDED, SCRIPT, List.of(voice(AudioSummaryVoiceType.D, Status.SUCCEEDED))), "COMPLETED"), 409, "Conflict");
        problem(callbackBody(result(c, Status.SUCCEEDED, List.of(), List.of(voice(AudioSummaryVoiceType.D, Status.SUCCEEDED, 0, 1))), "COMPLETED"), 409, "Conflict");
        assertThat(jdbc.queryForObject("SELECT status FROM message_audio_summary_execution", String.class)).isEqualTo("RUNNING");
        complete(c, AudioSummaryVoiceType.D).andExpect(status().isOk());
    }

    @Test
    void callbackErrorsUseActualProblemDetailsHttpResponses() throws Exception {
        Command c = start(AudioSummaryVoiceType.D);
        ObjectNode good = callbackBody(result(c, Status.SUCCEEDED, SCRIPT, List.of(voice(AudioSummaryVoiceType.D, Status.SUCCEEDED, 0, 1))), "COMPLETED");
        problem(good.deepCopy().put("tenantId", "other"), 400, "Bad Request");
        problem(good.deepCopy().put("executionId", "missing"), 404, "Not Found");
        problem(good.deepCopy().put("contractVersion", 1), 400, "Bad Request");
        problem(good.deepCopy().put("eventType", "SCRIPT_READY"), 400, "Bad Request");
        var wrongSource = good.deepCopy(); ((ObjectNode) wrongSource.path("result")).put("messageRef", "other");
        problem(wrongSource, 409, "Conflict");
        var wrongVoice = good.deepCopy(); ((ObjectNode)wrongVoice.path("result").path("audio").get(0)).put("voiceType", "S");
        problem(wrongVoice, 409, "Conflict");
        var invalidIndex = good.deepCopy(); ((ObjectNode)invalidIndex.path("result").path("audio").get(0).path("chunks").get(0)).put("chunkIndex", -1);
        problem(invalidIndex, 400, "Bad Request");
        for (String field : List.of("chunkIndex", "durationMs", "sizeBytes")) {
            var missing = good.deepCopy();
            ((ObjectNode)missing.path("result").path("audio").get(0).path("chunks").get(0)).remove(field);
            problem(missing, 400, "Bad Request");
            var explicitNull = good.deepCopy();
            ((ObjectNode)explicitNull.path("result").path("audio").get(0).path("chunks").get(0)).putNull(field);
            problem(explicitNull, 400, "Bad Request");
        }
        var missingResult = good.deepCopy(); missingResult.remove("result"); problem(missingResult, 400, "Bad Request");
        mvc.perform(post(CALLBACK).contentType(MediaType.APPLICATION_JSON).content(good.toString()))
                .andExpect(status().isBadRequest()).andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON));
        assertThat(generationStatus()).isEqualTo("RUNNING");
        assertThat(count("message_audio_summary_audio_chunk")).isZero();
    }

    @Test
    void storageFailureDoesNotExposeInternalDetails() throws Exception {
        var unavailable = org.mockito.Mockito.mock(AudioSummaryExecutionService.class);
        org.mockito.Mockito.when(unavailable.receive(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any()))
                .thenThrow(new AudioSummaryRequestException(AudioSummaryRequestException.Reason.PERSISTENCE_UNAVAILABLE,
                        new IllegalStateException("internal database credentials")));
        var localMvc = MockMvcBuilders.standaloneSetup(new AudioSummaryExecutionResultController(unavailable))
                .setControllerAdvice(new MessageAudioSummaryExceptionHandler()).addPlaceholderValue("api.version", "v1").build();
        var response = new AudioSummaryExecutionResult("execution", Command.TASK_TYPE, 2, Status.FAILED, null, "TTS_FAILED");
        localMvc.perform(post(CALLBACK).header("X-Tenant-Id", TENANT).contentType(MediaType.APPLICATION_JSON)
                .content(callbackBody(response, "FAILED").toString()))
                .andExpect(status().isServiceUnavailable()).andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(503)).andExpect(jsonPath("$.type").value("about:blank"))
                .andExpect(jsonPath("$.title").value("Service Unavailable")).andExpect(jsonPath("$.detail").isNotEmpty())
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("internal database credentials"))));
    }

    private Command start(AudioSummaryVoiceType type) { accept(type); service.dispatchPending(10); return command(starts.get(0)); }
    private int count(String table) { return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class); }
    private String availability(String type) {
        return jdbc.queryForObject("SELECT availability FROM message_audio_summary_generation WHERE voice_type=? ORDER BY attempt DESC LIMIT 1", String.class, type);
    }
    private org.springframework.test.web.servlet.ResultActions complete(Command c, AudioSummaryVoiceType... types) throws Exception {
        return callback(result(c, Status.SUCCEEDED, SCRIPT, java.util.Arrays.stream(types).map(t -> voice(t, Status.SUCCEEDED, 0, 1)).toList()), "COMPLETED");
    }
    private Audio voice(AudioSummaryVoiceType type, Status status, int... indices) {
        return new Audio(type, type, "audio-" + type, status, java.util.Arrays.stream(indices)
                .mapToObj(i -> new Chunk(i, "file-" + type + "-" + i, "wav", 500, 100, EXPIRY)).toList(), null, null);
    }
    private AudioSummaryExecutionResult result(Command c, Status status, List<UiPart> script, List<Audio> audio) {
        return new AudioSummaryExecutionResult(c.executionId(), Command.TASK_TYPE, 2, status, new Result(SOURCE.ref(), script, audio), null);
    }
    private org.springframework.test.web.servlet.ResultActions callback(AudioSummaryExecutionResult result, String event) throws Exception {
        return mvc.perform(post(CALLBACK).header("X-Tenant-Id", TENANT).contentType(MediaType.APPLICATION_JSON).content(callbackBody(result, event).toString()));
    }
    private ObjectNode callbackBody(AudioSummaryExecutionResult result, String event) {
        ObjectNode node = mapper.valueToTree(result);
        return node.put("eventId", "event-" + event + "-" + result.executionId()).put("tenantId", TENANT).put("eventType", event);
    }
    private void problem(ObjectNode body, int code, String title) throws Exception {
        mvc.perform(post(CALLBACK).header("X-Tenant-Id", TENANT).contentType(MediaType.APPLICATION_JSON).content(body.toString()))
                .andExpect(status().is(code)).andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.type").value("about:blank")).andExpect(jsonPath("$.title").value(title))
                .andExpect(jsonPath("$.status").value(code)).andExpect(jsonPath("$.detail").isNotEmpty());
    }
    private Command command(JsonNode request) { return mapper.convertValue(request, Command.class); }
    private void accept(AudioSummaryVoiceType type) { audio.create(request(type), type, assessments()); }
    private LabelTriggeredAudioSummaryRequest request(AudioSummaryVoiceType type) {
        Instant now = Instant.parse("2026-12-09T00:00:00Z");
        List<Recipient> recipients = type == AudioSummaryVoiceType.A
                ? List.of(recipient("user-d", AudioSummaryVoiceType.D), recipient("user-s", AudioSummaryVoiceType.S))
                : List.of(recipient("user-d", type));
        return new LabelTriggeredAudioSummaryRequest("request-1", "trigger-1", TENANT, "LABEL_MATCHED", SOURCE,
                recipients, now, now.plusSeconds(300), type);
    }
    private Recipient recipient(String id, AudioSummaryVoiceType type) { return new Recipient(id, type, List.of("label-1"), List.of("label-1")); }
    private List<RecipientAssessment> assessments() { return List.of(new RecipientAssessment("user-d", true, null), new RecipientAssessment("user-s", true, null)); }
    private String generationStatus() { return jdbc.queryForObject("SELECT status FROM message_audio_summary_generation", String.class); }
    private void makePollDue() { jdbc.update("UPDATE message_audio_summary_execution SET next_poll_at = CURRENT_TIMESTAMP"); }
}
