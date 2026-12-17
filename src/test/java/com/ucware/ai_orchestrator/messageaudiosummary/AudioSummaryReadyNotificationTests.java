package com.ucware.ai_orchestrator.messageaudiosummary;

import static org.assertj.core.api.Assertions.*;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.ucware.ai_orchestrator.global.infrastructure.http.ServiceApiKeyProperties.ApiKey;
import com.ucware.ai_orchestrator.global.infrastructure.http.ClientIngressProperties;
import com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryReadyNotificationService;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryExecutionGateway.*;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryExecutionResult;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryExecutionResult.*;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryLifecycle.RecipientAssessment;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryVoiceType;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest.*;
import com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.client.ClientIngressAudioSummaryClient;
import com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.persistence.*;

@ActiveProfiles("test")
@JdbcTest
@ExtendWith(OutputCaptureExtension.class)
@Import({JdbcAudioSummaryRepository.class, JdbcAudioSummaryExecutionRepository.class,
        JdbcAudioSummaryReadyNotificationRepository.class, AudioSummaryReadyNotificationTests.Config.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AudioSummaryReadyNotificationTests {
    private static final String TENANT = "ready-tenant";
    private static final SourceRef SOURCE = new SourceRef("MESSAGE", "ready-message");
    private static final Instant EXPIRY = Instant.parse("2099-01-01T00:00:00Z");
    private static final List<UiPart> SCRIPT = List.of(new UiPart(0, "첫 부분"), new UiPart(1, "다음 부분"));
    private static final Duration LEASE = Duration.ofSeconds(30);

    @TestConfiguration(proxyBeanMethods = false)
    static class Config {
        @Bean ObjectMapper mapper() { return new ObjectMapper().findAndRegisterModules(); }
    }

    @Autowired JdbcAudioSummaryRepository audio;
    @Autowired JdbcAudioSummaryExecutionRepository executions;
    @Autowired JdbcAudioSummaryReadyNotificationRepository notifications;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper mapper;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactionManager;
    private Command command;
    private HttpServer server;
    private com.sun.net.httpserver.HttpHandler readyHandler;
    private AudioSummaryReadyNotificationService service;
    private final List<JsonNode> received = new CopyOnWriteArrayList<>();
    private final List<String> keys = new CopyOnWriteArrayList<>();
    private final List<String> tenants = new CopyOnWriteArrayList<>();
    private volatile int responseStatus = 202;
    private volatile String receiptMode = "valid";

    @BeforeEach
    void setUp() throws Exception {
        audio.create(request(), AudioSummaryVoiceType.A, assessments(), "sender-1", "발신자");
        command = executions.prepare(executions.pending(TENANT, SOURCE).get(0),
                new Message(SOURCE.ref(), "제목", "본문", BodyFormat.TEXT)).orElseThrow();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var readyContext = server.createContext("/ai/deliveries/message-audio-summary/ready-notifications", exchange -> {
            received.add(mapper.readTree(exchange.getRequestBody()));
            keys.add(exchange.getRequestHeaders().getFirst("X-Service-Key"));
            tenants.add(exchange.getRequestHeaders().getFirst("X-Tenant-Id"));
            String delivery = received.get(received.size() - 1).path("data").path("delivery_id").asText();
            String receipt = switch (receiptMode) {
                case "mismatch" -> "{\"delivery_id\":\"other\",\"status\":\"ACCEPTED\"}";
                case "malformed" -> "invalid-json";
                case "array" -> "{\"results\":[{\"user_id\":\"user-d1\",\"delivery_id\":\"" + delivery
                        + "\",\"status\":\"ACCEPTED\",\"http_status\":202},{\"user_id\":\"user-d2\",\"delivery_id\":\""
                        + delivery + "\",\"status\":\"ACCEPTED\",\"http_status\":202}],\"accepted_count\":2,\"rejected_count\":0}";
                case "partial" -> "{\"results\":[{\"user_id\":\"user-d1\",\"delivery_id\":\"" + delivery
                        + "\",\"status\":\"ACCEPTED\",\"http_status\":202},{\"user_id\":\"user-d2\",\"delivery_id\":\""
                        + delivery + "\",\"status\":\"REJECTED\",\"http_status\":400}],\"accepted_count\":1,\"rejected_count\":1}";
                default -> "{\"delivery_id\":\"" + delivery + "\",\"status\":\"ACCEPTED\"}";
            };
            byte[] body = receipt.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(responseStatus, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        readyHandler = readyContext.getHandler();
        server.start();
        var properties = new ClientIngressProperties(URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                java.util.Map.of(), null, null, null, new ApiKey("X-Service-Key", "test-ingress-key"));
        service = new AudioSummaryReadyNotificationService(notifications, new ClientIngressAudioSummaryClient(properties, mapper));
    }

    @AfterEach
    void tearDown() {
        if (server != null) { server.stop(0); }
        jdbc.update("DELETE FROM message_audio_summary_request WHERE tenant_id = ?", TENANT);
        jdbc.update("DELETE FROM message_audio_summary_generation WHERE tenant_id = ?", TENANT);
    }

    @Test
    void waitsForZeroChunkAndScriptThenNotifiesOnlyEligibleRecipientsOfReadyVoice() {
        apply(SCRIPT, List.of());
        apply(List.of(), List.of(voice(AudioSummaryVoiceType.D, Status.RUNNING, 1)));
        dispatch();
        assertThat(received).isEmpty();
        apply(List.of(), List.of(voice(AudioSummaryVoiceType.D, Status.RUNNING, 0)));
        dispatch();
        assertThat(received).hasSize(1);
        assertThat(received.get(0).path("data").path("user_ids")).isEqualTo(mapper.valueToTree(List.of("user-d1", "user-d2")));
        assertThat(received.get(0).path("data").path("voice_type").asText()).isEqualTo("D");
        assertThat(received.get(0).path("data").has("user_id")).isFalse();
        for (var body : received) {
            assertThat(body.path("type").asText()).isEqualTo("MESSAGE_AUDIO_READY");
            var data = body.path("data");
            assertThat(data.size()).isEqualTo(15);
            assertThat(data.path("lifecycle_id").asText()).isEqualTo("ready-request");
            assertThat(data.has("lifecycleId")).isFalse();
            assertThat(data.path("state").asText()).isEqualTo("AUDIO_READY");
            assertThat(java.util.UUID.fromString(data.path("event_id").asText())).isNotNull();
            assertThat(data.path("revision").asLong()).isEqualTo(1);
            assertThat(Instant.parse(data.path("occurred_at").asText())).isBeforeOrEqualTo(Instant.now());
            assertThat(data.path("sendID").asText()).isEqualTo("sender-1");
            assertThat(data.path("sendName").asText()).isEqualTo("발신자");
            assertThat(data.path("schema_version").asInt()).isEqualTo(2);
            assertThat(data.path("tenant_id").asText()).isEqualTo(TENANT);
            assertThat(data.path("message_ref").asText()).isEqualTo(SOURCE.ref());
            assertThat(data.path("audio_ref").asText()).isEqualTo("audio-D");
            assertThat(data.path("expires_at").asText()).isEqualTo(EXPIRY.toString());
            assertThat(data.path("delivery_id").asText()).isNotBlank();
        }
        assertThat(received).extracting(n -> n.path("data").path("event_id").asText()).containsOnly(
                received.get(0).path("data").path("event_id").asText());
        assertThat(received).extracting(n -> n.path("data").path("delivery_id").asText()).doesNotHaveDuplicates();
        assertThat(keys).containsOnly("test-ingress-key");
        assertThat(tenants).containsOnly(TENANT);
        apply(List.of(), List.of(voice(AudioSummaryVoiceType.D, Status.RUNNING, 0)));
        apply(List.of(), List.of(voice(AudioSummaryVoiceType.S, Status.RUNNING, 0)));
        dispatch();
        assertThat(received).hasSize(2);
        assertThat(received.get(1).path("data").path("user_ids")).isEqualTo(mapper.valueToTree(List.of("user-s")));
        assertThat(received.get(1).path("data").path("voice_type").asText()).isEqualTo("S");
        assertThat(received.get(1).path("data").path("audio_ref").asText()).isEqualTo("audio-S");
        assertThat(received.get(1).path("data").path("revision").asLong()).isEqualTo(1);
        assertThat(received.get(1).path("data").path("event_id").asText())
                .isNotEqualTo(received.get(0).path("data").path("event_id").asText());
    }

    @Test
    void combinedGenerationNotifiesSRecipientsWhenSIsReadyAndDRecipientsWhenDIsReady() {
        assertThat(command.input().voice().type()).isEqualTo(AudioSummaryVoiceType.A);
        apply(SCRIPT, List.of(voice(AudioSummaryVoiceType.S, Status.RUNNING, 0)));
        dispatch();
        assertThat(received).hasSize(1);
        assertThat(received.get(0).path("data").path("voice_type").asText()).isEqualTo("S");
        assertThat(received.get(0).path("data").path("user_ids")).isEqualTo(mapper.valueToTree(List.of("user-s")));
        apply(List.of(), List.of(voice(AudioSummaryVoiceType.D, Status.RUNNING, 0)));
        dispatch();
        assertThat(received).hasSize(2);
        assertThat(received.get(1).path("data").path("voice_type").asText()).isEqualTo("D");
        assertThat(received.get(1).path("data").path("user_ids")).isEqualTo(mapper.valueToTree(List.of("user-d1", "user-d2")));
        assertThat(received).allSatisfy(body -> assertThat(body.path("data").path("delivery_id"))
                .isEqualTo(body.path("data").path("event_id")));
    }

    @Test
    void concurrentWorkersCannotSplitOrDuplicateOneRecipientGroup() throws Exception {
        apply(SCRIPT, List.of(voice(AudioSummaryVoiceType.D, Status.RUNNING, 0)));
        var workers = java.util.concurrent.Executors.newFixedThreadPool(2);
        var start = new java.util.concurrent.CountDownLatch(1);
        try {
            var first = workers.submit(() -> { start.await(); return notifications.claim(1, LEASE); });
            var second = workers.submit(() -> { start.await(); return notifications.claim(1, LEASE); });
            start.countDown();
            var claimed = java.util.stream.Stream.concat(first.get(5, java.util.concurrent.TimeUnit.SECONDS).stream(),
                    second.get(5, java.util.concurrent.TimeUnit.SECONDS).stream()).toList();
            assertThat(claimed).hasSize(1);
            assertThat(claimed.get(0).notification().userIds()).containsExactly("user-d1", "user-d2");
            assertThat(pendingCount()).isEqualTo(2);
            notifications.accepted(claimed.get(0));
            assertThat(pendingCount()).isZero();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_ready_notification WHERE tenant_id = ? AND status = 'ACCEPTED'",
                    Integer.class, TENANT)).isEqualTo(2);
        } finally { workers.shutdownNow(); }
    }

    @Test
    void delayedMemberDefersEntireGroupWithoutBlockingOtherReadyVoice() {
        apply(SCRIPT, List.of(voice(AudioSummaryVoiceType.D, Status.RUNNING, 0),
                voice(AudioSummaryVoiceType.S, Status.RUNNING, 0)));
        jdbc.update("UPDATE message_audio_summary_ready_notification SET next_attempt_at = TIMESTAMP '2098-01-01 00:00:00' WHERE tenant_id = ? AND user_id = 'user-d2'", TENANT);
        service.dispatch(1, LEASE);
        assertThat(received).hasSize(1);
        assertThat(received.get(0).path("data").path("voice_type").asText()).isEqualTo("S");
        assertThat(pendingCount()).isEqualTo(2);
        due(); dispatch();
        assertThat(received).hasSize(2);
        assertThat(received.get(1).path("data").path("user_ids")).isEqualTo(mapper.valueToTree(List.of("user-d1", "user-d2")));
        assertThat(pendingCount()).isZero();
    }

    @Test
    void lateScriptCreatesPendingDeliveriesAndCompletionOrReuseDoesNotCreateAnotherPush() {
        apply(List.of(), List.of(voice(AudioSummaryVoiceType.D, Status.RUNNING, 0)));
        assertThat(pendingCount()).isZero();
        apply(SCRIPT, List.of());
        assertThat(pendingCount()).isEqualTo(2);
        dispatch();
        var completed = new AudioSummaryExecutionResult(command.executionId(), Command.TASK_TYPE, 2, Status.SUCCEEDED,
                new Result(SOURCE.ref(), SCRIPT, List.of(voice(AudioSummaryVoiceType.D, Status.SUCCEEDED, 0, 1),
                        voice(AudioSummaryVoiceType.S, Status.SUCCEEDED, 0, 1))), null);
        executions.apply(TENANT, completed);
        dispatch();
        audio.create(request(), AudioSummaryVoiceType.A, assessments());
        dispatch();
        assertThat(received).hasSize(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_ready_notification WHERE tenant_id = ?", Integer.class, TENANT)).isEqualTo(3);
    }

    @Test
    void independentLifecyclesShareCompletedAudioAndReceiveTheirOwnNotifications() {
        executions.apply(TENANT, new AudioSummaryExecutionResult(command.executionId(), Command.TASK_TYPE, 2, Status.SUCCEEDED,
                new Result(SOURCE.ref(), SCRIPT, List.of(voice(AudioSummaryVoiceType.D, Status.SUCCEEDED, 0, 1),
                        voice(AudioSummaryVoiceType.S, Status.SUCCEEDED, 0, 1))), null));
        dispatch();
        var original = request();
        var second = new LabelTriggeredAudioSummaryRequest("2222", original.triggerId(), TENANT, "LABEL_MATCHED", SOURCE,
                original.recipients(), original.occurredAt(), original.expiresAt(), AudioSummaryVoiceType.A);
        var result = audio.create(second, AudioSummaryVoiceType.A, assessments(), "sender-1", "발신자");
        assertThat(result.created()).isTrue();
        assertThat(result.generations()).allSatisfy(g ->
                assertThat(g.resolution()).isEqualTo(com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryRepository.Resolution.REUSED));
        dispatch();
        assertThat(received).hasSize(4);
        assertThat(received.subList(2, 4)).extracting(n -> n.path("data").path("revision").asLong()).containsOnly(1L);
        var originalEvents = received.subList(0, 2).stream().map(n -> n.path("data").path("event_id").asText()).toList();
        assertThat(received.subList(2, 4)).allSatisfy(n ->
                assertThat(n.path("data").path("event_id").asText()).isNotIn(originalEvents));
        assertThat(received.subList(2, 4)).allSatisfy(body ->
                assertThat(body.path("data").path("lifecycle_id").asText()).isEqualTo("2222"));
        assertThat(received).extracting(n -> n.path("data").path("audio_ref").asText())
                .containsOnly("audio-D", "audio-S");
        assertThat(received).extracting(n -> n.path("data").path("delivery_id").asText()).doesNotHaveDuplicates();
        audio.create(second, AudioSummaryVoiceType.A, assessments());
        dispatch();
        assertThat(received).hasSize(4);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_generation WHERE tenant_id = ?", Integer.class, TENANT)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_execution WHERE tenant_id = ?", Integer.class, TENANT)).isEqualTo(1);
    }

    @Test
    void aNewLifecycleJoinsRunningAudioAndGetsNotifiedAlongsideTheOriginal() {
        var original = request();
        var second = new LabelTriggeredAudioSummaryRequest("2222", "trigger-2222", TENANT, "LABEL_MATCHED", SOURCE,
                List.of(recipient("user-s", AudioSummaryVoiceType.S)), original.occurredAt(), original.expiresAt(), AudioSummaryVoiceType.S);
        var result = audio.create(second, AudioSummaryVoiceType.S, List.of(new RecipientAssessment("user-s", true, null)));
        assertThat(result.generations().get(0).resolution()).isEqualTo(
                com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryRepository.Resolution.WAITING);
        apply(SCRIPT, List.of(voice(AudioSummaryVoiceType.S, Status.RUNNING, 0)));
        dispatch();
        assertThat(received).hasSize(2);
        assertThat(received).extracting(n -> n.path("data").path("lifecycle_id").asText())
                .containsExactlyInAnyOrder("ready-request", "2222");
        assertThat(received).allSatisfy(n -> assertThat(n.path("data").path("audio_ref").asText()).isEqualTo("audio-S"));
    }

    @Test
    void regeneratedVoiceKeepsLifecycleAndClientReadyRevision() {
        apply(SCRIPT, List.of(voice(AudioSummaryVoiceType.D, Status.RUNNING, 0)));
        dispatch();
        var original = received.get(0).path("data");
        apply(List.of(), List.of(new Audio(AudioSummaryVoiceType.D, AudioSummaryVoiceType.D,
                "audio-D", Status.FAILED, List.of(), null, "TTS_FAILED")));
        audio.create(request(), AudioSummaryVoiceType.A, assessments());
        command = executions.prepare(executions.pending(TENANT, SOURCE).get(0),
                new Message(SOURCE.ref(), "제목", "본문", BodyFormat.TEXT)).orElseThrow();
        apply(SCRIPT, List.of(new Audio(AudioSummaryVoiceType.D, AudioSummaryVoiceType.D,
                "audio-new-D", Status.RUNNING,
                List.of(new Chunk(0, "new-chunk-D", "wav", 500, 100, EXPIRY)), null, null)));
        dispatch();
        assertThat(received).hasSize(2);
        var regenerated = received.get(1).path("data");
        assertThat(regenerated.path("lifecycle_id")).isEqualTo(original.path("lifecycle_id"));
        assertThat(regenerated.path("revision").asLong()).isEqualTo(1);
        assertThat(regenerated.path("event_id")).isNotEqualTo(original.path("event_id"));
        assertThat(regenerated.path("delivery_id")).isNotEqualTo(original.path("delivery_id"));
        assertThat(regenerated.path("audio_ref").asText()).isEqualTo("audio-new-D");
    }

    @Test
    void invalidReceiptFailsWithoutRetry(CapturedOutput output) {
        apply(SCRIPT, List.of(voice(AudioSummaryVoiceType.D, Status.RUNNING, 0)));
        receiptMode = "mismatch";
        dispatch();
        due(); dispatch();
        assertThat(received).hasSize(1);
        assertThat(pendingCount()).isZero();
        assertThat(failedCount()).isEqualTo(2);
        assertThat(received.get(0).path("data").path("user_ids")).isEqualTo(mapper.valueToTree(List.of("user-d1", "user-d2")));
        String deliveryId = received.get(0).path("data").path("delivery_id").asText();
        assertThat(output.getOut())
                .contains("Audio summary Ingress request. deliveryId=" + deliveryId + ", method=POST, url=http://127.0.0.1:"
                        + server.getAddress().getPort() + "/ai/deliveries/message-audio-summary/ready-notifications")
                .contains("httpStatus=202", "reason=INVALID_ACCEPTANCE_RECEIPT", "failed permanently")
                .doesNotContain("test-ingress-key", "\"schema_version\"");
    }

    @Test
    void recipientResultsAcceptWholeGroupOnlyWhenEveryUserIsAccepted(CapturedOutput output) {
        apply(SCRIPT, List.of(voice(AudioSummaryVoiceType.D, Status.RUNNING, 0)));
        receiptMode = "partial";
        dispatch();
        assertThat(failedCount()).isEqualTo(2);
        assertThat(output.getOut()).contains("userId=user-d2", "status=REJECTED", "httpStatus=400");
        due(); dispatch();
        assertThat(received).hasSize(1);
    }

    @Test
    void completeRecipientResultsAreAccepted() {
        apply(SCRIPT, List.of(voice(AudioSummaryVoiceType.D, Status.RUNNING, 0)));
        receiptMode = "array";
        dispatch();
        assertThat(received).hasSize(1);
        assertThat(pendingCount()).isZero();
        assertThat(failedCount()).isZero();
    }

    @Test
    void malformedReceiptFailsWithoutRetry() {
        apply(SCRIPT, List.of(voice(AudioSummaryVoiceType.S, Status.RUNNING, 0)));
        receiptMode = "malformed";
        dispatch();
        due(); dispatch();
        assertThat(received).hasSize(1);
        assertThat(failedCount()).isEqualTo(1);
    }

    @Test
    void unexpectedHttpStatusFailsWithoutRetry() {
        apply(SCRIPT, List.of(voice(AudioSummaryVoiceType.S, Status.RUNNING, 0)));
        responseStatus = 503;
        dispatch();
        responseStatus = 202;
        due(); dispatch();
        assertThat(received).hasSize(1);
        assertThat(failedCount()).isEqualTo(1);
    }

    @Test
    void connectionFailureLogsTargetAndExceptionTypesWithoutAcceptingDelivery(CapturedOutput output) {
        apply(SCRIPT, List.of(voice(AudioSummaryVoiceType.S, Status.RUNNING, 0)));
        int port = server.getAddress().getPort();
        server.stop(0);
        server = null;
        dispatch();
        assertThat(pendingCount()).isZero();
        assertThat(failedCount()).isEqualTo(1);
        assertThat(output.getOut()).contains("Audio summary Ingress failed.",
                        "url=http://127.0.0.1:" + port + "/ai/deliveries/message-audio-summary/ready-notifications",
                        "reason=TRANSPORT_FAILURE", "errorType=ConnectException", "causeType=", "elapsedMs=")
                .doesNotContain("test-ingress-key", "Audio summary Ingress accepted.");
    }

    @Test
    void legacyRequestWithoutSenderStillDeliversWithoutInventingSenderValues() {
        jdbc.update("UPDATE message_audio_summary_request SET send_id = NULL, send_name = NULL WHERE tenant_id = ?", TENANT);
        apply(SCRIPT, List.of(voice(AudioSummaryVoiceType.S, Status.RUNNING, 0)));
        dispatch();
        assertThat(received).hasSize(1);
        assertThat(received.get(0).path("data").has("sendID")).isFalse();
        assertThat(received.get(0).path("data").has("sendName")).isFalse();
    }

    @Test
    void failedOrExpiredAudioIsNotSentAndExpiredLeaseNeverResends() {
        apply(SCRIPT, List.of(voice(AudioSummaryVoiceType.D, Status.RUNNING, 0)));
        var stale = notifications.claim(1, LEASE).get(0);
        assertThat(notifications.claim(1, LEASE)).isEmpty();
        due();
        assertThat(notifications.claim(1, LEASE)).isEmpty();
        notifications.accepted(stale);
        assertThat(pendingCount()).isZero();
        assertThat(failedCount()).isEqualTo(2);
        apply(List.of(), List.of(new Audio(AudioSummaryVoiceType.D, AudioSummaryVoiceType.D, "audio-D", Status.FAILED, List.of(), null, "TTS_FAILED")));
        due(); dispatch();
        assertThat(received).isEmpty();
        jdbc.update("UPDATE message_audio_summary_ready_notification SET expires_at = TIMESTAMP '2000-01-01 00:00:00' WHERE tenant_id = ?", TENANT);
        dispatch();
        assertThat(pendingCount()).isZero();
    }

    @Test
    void rollbackRemovesChunkAndNotificationTogetherAndReuseCanRegisterMissingDelivery() {
        var transaction = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        assertThatThrownBy(() -> transaction.executeWithoutResult(status -> {
            apply(SCRIPT, List.of(voice(AudioSummaryVoiceType.S, Status.RUNNING, 0)));
            assertThat(pendingCount()).isEqualTo(1);
            throw new IllegalStateException("rollback");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(pendingCount()).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_ready_event WHERE tenant_id = ?", Integer.class, TENANT)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_audio_chunk WHERE tenant_id = ?", Integer.class, TENANT)).isZero();
        executions.apply(TENANT, new AudioSummaryExecutionResult(command.executionId(), Command.TASK_TYPE, 2, Status.SUCCEEDED,
                new Result(SOURCE.ref(), SCRIPT, List.of(voice(AudioSummaryVoiceType.D, Status.SUCCEEDED, 0, 1),
                        voice(AudioSummaryVoiceType.S, Status.SUCCEEDED, 0, 1))), null));
        // A previously generated result can be reused even if no notification has been registered yet.
        jdbc.update("DELETE FROM message_audio_summary_ready_notification WHERE tenant_id = ?", TENANT);
        audio.create(request(), AudioSummaryVoiceType.A, assessments());
        assertThat(pendingCount()).isEqualTo(3);
        dispatch();
        assertThat(received).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/custom/deliveries", "/custom/deliveries/", "custom/deliveries"})
    void appendsReadyEndpointToConfiguredDeliveryPath(String deliveryPath) {
        server.createContext("/custom/deliveries/message-audio-summary/ready-notifications", readyHandler);
        var properties = new ClientIngressProperties(
                URI.create("http://127.0.0.1:" + server.getAddress().getPort()), java.util.Map.of(),
                deliveryPath, null, null, new ApiKey("X-Service-Key", "test-ingress-key"));
        new ClientIngressAudioSummaryClient(properties, mapper).notifyReady(
                new com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryReadyNotificationGateway.Notification(
                        TENANT, List.of("user-s"), AudioSummaryVoiceType.S, "delivery-path-test", SOURCE.ref(), "audio-S", EXPIRY, null, null, "ready-request",
                        "path-event", 1, "READY", Instant.parse("2026-12-11T00:00:00Z")));
        assertThat(received).hasSize(1);
        assertThat(received.get(0).path("data").path("delivery_id").asText()).isEqualTo("delivery-path-test");
    }

    private void dispatch() { service.dispatch(20, LEASE); }
    private void due() { jdbc.update("UPDATE message_audio_summary_ready_notification SET next_attempt_at = CURRENT_TIMESTAMP WHERE tenant_id = ?", TENANT); }
    private int pendingCount() { return jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_ready_notification WHERE tenant_id = ? AND status = 'PENDING'", Integer.class, TENANT); }
    private int failedCount() { return jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_ready_notification WHERE tenant_id = ? AND status = 'FAILED'", Integer.class, TENANT); }
    private void apply(List<UiPart> script, List<Audio> voices) {
        executions.apply(TENANT, new AudioSummaryExecutionResult(command.executionId(), Command.TASK_TYPE, 2, Status.RUNNING,
                new Result(SOURCE.ref(), script, voices), null));
    }
    private Audio voice(AudioSummaryVoiceType type, Status status, int... indices) {
        return new Audio(type, type, "audio-" + type, status,
                java.util.Arrays.stream(indices).mapToObj(i -> new Chunk(i, "chunk-" + type + "-" + i, "wav", 500, 100, EXPIRY)).toList(), null, null);
    }
    private LabelTriggeredAudioSummaryRequest request() {
        return new LabelTriggeredAudioSummaryRequest("ready-request", "ready-trigger", TENANT, "LABEL_MATCHED", SOURCE,
                List.of(recipient("user-d1", AudioSummaryVoiceType.D), recipient("user-d2", AudioSummaryVoiceType.D),
                        recipient("user-s", AudioSummaryVoiceType.S), recipient("denied", AudioSummaryVoiceType.D)),
                Instant.parse("2026-12-11T00:00:00Z"), EXPIRY, AudioSummaryVoiceType.A);
    }
    private Recipient recipient(String id, AudioSummaryVoiceType type) { return new Recipient(id, type, List.of("label"), List.of("label")); }
    private List<RecipientAssessment> assessments() {
        return List.of(new RecipientAssessment("user-d1", true, null), new RecipientAssessment("user-d2", true, null),
                new RecipientAssessment("user-s", true, null), new RecipientAssessment("denied", false, "PERMISSION_DENIED"));
    }
}
