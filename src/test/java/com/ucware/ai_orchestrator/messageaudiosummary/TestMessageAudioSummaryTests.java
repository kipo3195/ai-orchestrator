package com.ucware.ai_orchestrator.messageaudiosummary;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.ucware.ai_orchestrator.global.infrastructure.http.ServiceApiKeyProperties;
import com.ucware.ai_orchestrator.messageaudiosummary.application.*;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.*;
import com.ucware.ai_orchestrator.messageaudiosummary.controller.*;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.TestAudioSummarySource;
import com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.client.*;
import com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.config.AudioSummaryAiProperties;
import com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.persistence.*;
import com.ucware.ai_orchestrator.policy.application.AiExecutionPolicyService;
import com.ucware.ai_orchestrator.policy.domain.*;

@ActiveProfiles("test")
@JdbcTest(properties = {"message-audio-summary.test-api.enabled=true",
        "message-audio-summary.test-api.api-key=test-only-key"})
@Import({JdbcAudioSummaryRepository.class, JdbcAudioSummaryTextRepository.class,
        JdbcAudioSummaryExecutionRepository.class, JdbcTestAudioSummaryMessageRepository.class,
        TestMessageAudioSummarySourceRouter.class, MessageAudioSummaryTriggerService.class,
        TestMessageAudioSummaryService.class, TestMessageAudioSummaryTests.Config.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class TestMessageAudioSummaryTests {
    private static final String PATH = "/api/v1/test/message-audio-summaries/label-triggered";
    private static final String NORMAL = "/api/v1/message-audio-summaries/label-triggered";

    @TestConfiguration(proxyBeanMethods = false)
    static class Config {
        @Bean ObjectMapper objectMapper() { return new ObjectMapper().findAndRegisterModules(); }
        @Bean AtomicInteger ownerCalls() { return new AtomicInteger(); }
        @Bean AtomicBoolean enabledPolicy() { return new AtomicBoolean(true); }
        @Bean("messageOwnerAudioSummarySourceQuery") AudioSummarySourceQuery owner(AtomicInteger calls) {
            return (tenant, ref, recipients) -> {
                calls.incrementAndGet();
                throw new AudioSummaryRequestException(AudioSummaryRequestException.Reason.SOURCE_UNAVAILABLE);
            };
        }
        @Bean AiExecutionPolicyService policy(AtomicBoolean enabledPolicy) {
            return new AiExecutionPolicyService(
                    () -> AiPolicySnapshot.initialized(Map.of("ucware", enabledPolicy.get()),
                            Map.of(new FeaturePolicyKey("ucware", AiFeature.MESSAGE_AUDIO_SUMMARY), true), Instant.now()),
                    (tenant, user) -> UserAiPolicyResolution.resolved(UserAiPolicyStatus.ENABLED));
        }
    }

    @Autowired TestMessageAudioSummaryService testService;
    @Autowired MessageAudioSummaryTriggerService handler;
    @Autowired TestMessageAudioSummarySourceRouter source;
    @Autowired JdbcAudioSummaryExecutionRepository executions;
    @Autowired JdbcAudioSummaryRepository audio;
    @Autowired JdbcTemplate jdbc;
    @Autowired JdbcClient jdbcClient;
    @Autowired ObjectMapper mapper;
    @Autowired AtomicInteger ownerCalls;
    @Autowired AtomicBoolean enabledPolicy;
    private MockMvc mvc;
    private HttpServer omni;
    private final List<JsonNode> starts = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        mvc = MockMvcBuilders.standaloneSetup(new TestMessageAudioSummaryController(testService),
                        new MessageAudioSummaryController(handler))
                .setControllerAdvice(new MessageAudioSummaryExceptionHandler())
                .addPlaceholderValue("api.version", "v1").build();
        omni = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        omni.createContext("/ai/v1/message-audio-summary/generate", exchange -> {
            var request = mapper.readTree(exchange.getRequestBody());
            starts.add(request);
            byte[] response = mapper.writeValueAsBytes(mapper.createObjectNode()
                    .put("executionId", request.path("execution_id").asText())
                    .put("taskType", "MESSAGE_AUDIO_SUMMARY").put("contractVersion", 2).put("status", "ACCEPTED"));
            exchange.sendResponseHeaders(202, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        omni.start();
    }

    @AfterEach
    void cleanUp() {
        omni.stop(0);
        jdbc.update("DELETE FROM message_audio_summary_request");
        jdbc.update("DELETE FROM message_audio_summary_generation");
        jdbc.update("DELETE FROM message_audio_summary_test_message");
        ownerCalls.set(0);
        enabledPolicy.set(true);
    }

    @Test
    void suppliedMessageSurvivesAdapterRecreationAndIsSentToOmniWithoutOwnerLookup() throws Exception {
        var response = perform(body()).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.outcome").value("CREATED"))
                .andExpect(jsonPath("$.eligibleRecipientCount").value(1))
                .andReturn().getResponse().getContentAsString();
        String ref = mapper.readTree(response).path("sourceRef").path("ref").asText();
        assertThat(ref).startsWith("test-message:").isNotEqualTo("message-1");
        // New repository/router instances model recovery without any request-local state.
        var recoveredSource = new TestMessageAudioSummarySourceRouter((t, r, ids) -> {
            throw new AssertionError("Test messages must not reach Message owner");
        }, new JdbcTestAudioSummaryMessageRepository(jdbcClient, mapper));
        var gateway = new OmniAiAudioSummaryClient(new AudioSummaryAiProperties(
                URI.create("http://127.0.0.1:" + omni.getAddress().getPort()), null, null, null, null, 10),
                mapper, new ServiceApiKeyProperties(null, null));
        var executionService = new AudioSummaryExecutionService(executions, recoveredSource, gateway, 10);
        executionService.dispatchPending(10);
        assertThat(starts).hasSize(1);
        var message = starts.get(0).path("input").path("message");
        assertThat(message.path("message_ref").asText()).isEqualTo(ref);
        assertThat(message.path("subject").asText()).isEqualTo("테스트 제목");
        assertThat(message.path("body").asText()).isEqualTo("회의는 내일 오전 10시입니다.");
        assertThat(message.path("body_format").asText()).isEqualTo("TEXT");
        assertThat(ownerCalls.get()).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM message_audio_summary_generation", String.class))
                .isEqualTo("RUNNING");
        var callbackMvc = MockMvcBuilders.standaloneSetup(new AudioSummaryExecutionResultController(executionService))
                .setControllerAdvice(new MessageAudioSummaryExceptionHandler())
                .addPlaceholderValue("api.version", "v1").build();
        String executionId = starts.get(0).path("execution_id").asText();
        var callback = mapper.createObjectNode().put("eventId", "test-event").put("tenantId", "ucware")
                .put("executionId", executionId).put("taskType", "MESSAGE_AUDIO_SUMMARY")
                .put("contractVersion", 2).put("eventType", "SCRIPT_READY").put("status", "RUNNING");
        callback.putObject("result").put("messageRef", ref).putArray("uiParts")
                .addObject().put("chunkIndex", 0).put("uiText", "내일 오전 10시 회의");
        callbackMvc.perform(post("/api/v1/message-audio-summaries/execution-results")
                .header("X-Tenant-Id", "ucware").contentType(MediaType.APPLICATION_JSON).content(callback.toString()))
                .andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT ui_text FROM message_audio_summary_ui_part", String.class))
                .isEqualTo("내일 오전 10시 회의");
    }

    @Test
    void identicalRetryReusesAcceptanceAndChangedBodyConflictsWithoutOverwrite() throws Exception {
        var body = body();
        perform(body).andExpect(status().isAccepted());
        perform(body).andExpect(status().isOk()).andExpect(jsonPath("$.outcome").value("EXISTING"));
        ((ObjectNode) body.path("message")).put("body", "변경된 본문");
        problem(perform(body), 409, "Conflict");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_request", Integer.class)).isEqualTo(1);
        assertThat(source.findContent("ucware", TestAudioSummarySource.reference("ucware", "message-1"),
                List.of("user-1")).body()).isEqualTo("회의는 내일 오전 10시입니다.");
    }

    @Test
    void concurrentIdenticalRequestsCreateOnlyOneAcceptance() throws Exception {
        String payload = body().toString();
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        var start = new java.util.concurrent.CountDownLatch(1);
        try {
            java.util.concurrent.Callable<Integer> submit = () -> {
                start.await();
                return mvc.perform(post(PATH).header("X-Test-Api-Key", "test-only-key")
                        .contentType(MediaType.APPLICATION_JSON).content(payload))
                        .andReturn().getResponse().getStatus();
            };
            var first = executor.submit(submit);
            var second = executor.submit(submit);
            start.countDown();
            assertThat(List.of(first.get(10, java.util.concurrent.TimeUnit.SECONDS),
                    second.get(10, java.util.concurrent.TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(202, 200);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_request", Integer.class)).isEqualTo(1);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void conflictingIdentityRollsBackNewSource() throws Exception {
        var body = body();
        perform(body).andExpect(status().isAccepted());
        ((ObjectNode) body.path("sourceRef")).put("ref", "another-message");
        problem(perform(body), 409, "Conflict");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_test_message", Integer.class)).isEqualTo(1);
    }

    @Test
    void policyEvaluationAndExpiryRemainInForce() throws Exception {
        enabledPolicy.set(false);
        perform(body()).andExpect(status().isOk()).andExpect(jsonPath("$.outcome").value("REJECTED"))
                .andExpect(jsonPath("$.reason").value("NO_ELIGIBLE_RECIPIENTS"));
        var expired = body().put("occurredAt", "2020-01-01T00:00:00Z").put("expiresAt", "2020-01-01T00:05:00Z");
        perform(expired).andExpect(status().isOk()).andExpect(jsonPath("$.reason").value("TRIGGER_EXPIRED"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_request", Integer.class)).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "wrong-key"})
    void missingOrInvalidKeyReturnsProblem403WithoutWrites(String key) throws Exception {
        var request = post(PATH).contentType(MediaType.APPLICATION_JSON).content(body().toString());
        if (!key.isEmpty()) { request.header("X-Test-Api-Key", key); }
        problem(mvc.perform(request), 403, "Forbidden");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_test_message", Integer.class)).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing-message", "blank-body", "invalid-format", "invalid-labels", "top-user", "invalid-voice"})
    void invalidContractReturnsProblem400(String invalid) throws Exception {
        var body = body();
        switch (invalid) {
            case "missing-message" -> body.remove("message");
            case "blank-body" -> ((ObjectNode) body.path("message")).put("body", " ");
            case "invalid-format" -> ((ObjectNode) body.path("message")).put("bodyFormat", "PDF");
            case "invalid-labels" -> ((ObjectNode) body.path("recipients").get(0)).putArray("eligibleLabelIds").add("other");
            case "top-user" -> body.put("userId", "user-1");
            case "invalid-voice" -> ((ObjectNode) body.path("audioOptions")).put("voiceType", "S");
            default -> throw new AssertionError(invalid);
        }
        problem(perform(body), 400, "Bad Request");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_test_message", Integer.class)).isZero();
    }

    @Test
    void productionEndpointStillUsesOwnerAndRejectsTestReferences() throws Exception {
        var body = body();
        body.remove("message");
        problem(mvc.perform(post(NORMAL).contentType(MediaType.APPLICATION_JSON).content(body.toString())),
                503, "Service Unavailable");
        assertThat(ownerCalls.get()).isEqualTo(1);
        ((ObjectNode) body.path("sourceRef")).put("ref", "test-message:reserved");
        problem(mvc.perform(post(NORMAL).contentType(MediaType.APPLICATION_JSON).content(body.toString())),
                400, "Bad Request");
        assertThat(ownerCalls.get()).isEqualTo(1);
    }

    @Test
    void testLookupIsTenantScopedAndNeverFallsBackToOwner() {
        assertThat(source.findMessage("another-tenant", "test-message:missing", List.of("user-1"))).isEmpty();
        assertThatThrownBy(() -> source.findContent("ucware", "test-message:missing", List.of("user-1")))
                .isInstanceOf(AudioSummaryRequestException.class);
        assertThat(ownerCalls.get()).isZero();
    }

    private ObjectNode body() throws Exception {
        var body = (ObjectNode) mapper.readTree("""
                {"requestId":"test-request-1","triggerId":"test-trigger-1","tenantId":"ucware",
                 "triggerType":"LABEL_MATCHED","sourceRef":{"type":"MESSAGE","ref":"message-1"},
                 "recipients":[{"userId":"user-1","voiceType":"D",
                   "matchedLabelIds":["label-1"],"eligibleLabelIds":["label-1"]}],
                 "audioOptions":{"voiceType":"D"},
                 "message":{"subject":"테스트 제목","body":"회의는 내일 오전 10시입니다.","bodyFormat":"TEXT"}}
                """);
        Instant now = audio.currentTime();
        return body.put("occurredAt", now.toString()).put("expiresAt", now.plusSeconds(300).toString());
    }

    private ResultActions perform(ObjectNode body) throws Exception {
        return mvc.perform(post(PATH).header("X-Test-Api-Key", "test-only-key")
                .contentType(MediaType.APPLICATION_JSON).content(body.toString()));
    }

    private void problem(ResultActions result, int status, String title) throws Exception {
        result.andExpect(status().is(status)).andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.type").value("about:blank")).andExpect(jsonPath("$.title").value(title))
                .andExpect(jsonPath("$.status").value(status)).andExpect(jsonPath("$.detail").isNotEmpty())
                .andExpect(jsonPath("$.instance").isNotEmpty());
    }
}
