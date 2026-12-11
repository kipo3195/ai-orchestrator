package com.ucware.ai_orchestrator.messageaudiosummary;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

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
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.ucware.ai_orchestrator.global.infrastructure.http.ServiceApiKeyProperties;
import com.ucware.ai_orchestrator.messageaudiosummary.application.MessageAudioSummaryTriggerService;
import com.ucware.ai_orchestrator.messageaudiosummary.controller.MessageAudioSummaryController;
import com.ucware.ai_orchestrator.messageaudiosummary.controller.MessageAudioSummaryExceptionHandler;
import com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.client.WebSocketServiceAudioSummarySourceQuery;
import com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.config.AudioSummaryQueryProperties;
import com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.persistence.JdbcAudioSummaryRepository;
import com.ucware.ai_orchestrator.policy.application.AiExecutionPolicyService;
import com.ucware.ai_orchestrator.policy.domain.AiFeature;
import com.ucware.ai_orchestrator.policy.domain.AiPolicySnapshot;
import com.ucware.ai_orchestrator.policy.domain.FeaturePolicyKey;
import com.ucware.ai_orchestrator.policy.domain.UserAiPolicyResolution;
import com.ucware.ai_orchestrator.policy.domain.UserAiPolicyStatus;

/** Real controller, application, JDBC and HTTP client against a local Message owner stand-in. */
@ActiveProfiles("test")
@JdbcTest(properties = "logging.level.com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.client=DEBUG")
@ExtendWith(OutputCaptureExtension.class)
@Import({JdbcAudioSummaryRepository.class, MessageAudioSummaryAcceptanceTests.Config.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class MessageAudioSummaryAcceptanceTests {

    @TestConfiguration(proxyBeanMethods = false)
    static class Config {
        @Bean ObjectMapper objectMapper() { return new ObjectMapper().findAndRegisterModules(); }
    }

    @Autowired JdbcAudioSummaryRepository repository;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper mapper;
    private HttpServer owner;
    private MockMvc mvc;
    private WebSocketServiceAudioSummarySourceQuery source;
    private final List<OwnerRequest> ownerRequests = new CopyOnWriteArrayList<>();
    private int ownerStatus = 200;
    private String ownerBody;
    private boolean missingSource;
    private String sourceRecipientIds = "user-0|user-1|user-2|user-3|user-4|user-5|user-6|user-7|user-8|user-9";
    private boolean slowOwner;
    private boolean userPolicyUnavailable;
    private boolean globalEnabled = true;

    @BeforeEach
    void setUp() throws Exception {
        owner = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        owner.createContext("/rest/his_note", this::handleOwner);
        owner.start();
        var properties = new AudioSummaryQueryProperties(
                URI.create("http://127.0.0.1:" + owner.getAddress().getPort()), null, "ucware",
                Duration.ofSeconds(1), Duration.ofMillis(200));
        source = new WebSocketServiceAudioSummarySourceQuery(properties, mapper,
                new ServiceApiKeyProperties(new ServiceApiKeyProperties.ApiKey("X-Service-Key", "test-key"), null));
        var policies = new AiExecutionPolicyService(
                () -> AiPolicySnapshot.initialized(Map.of("ucware", globalEnabled),
                        Map.of(new FeaturePolicyKey("ucware", AiFeature.MESSAGE_AUDIO_SUMMARY), true), Instant.now()),
                (tenant, user) -> userPolicyUnavailable ? UserAiPolicyResolution.unavailable()
                        : UserAiPolicyResolution.resolved(UserAiPolicyStatus.ENABLED));
        var service = new MessageAudioSummaryTriggerService(repository, source, policies);
        mvc = MockMvcBuilders.standaloneSetup(new MessageAudioSummaryController(service))
                .setControllerAdvice(new MessageAudioSummaryExceptionHandler())
                .addPlaceholderValue("api.version", "v1").build();
    }

    @AfterEach
    void cleanUp() {
        owner.stop(0);
        jdbc.update("DELETE FROM message_audio_summary_request");
        jdbc.update("DELETE FROM message_audio_summary_generation");
    }

    @Test
    void ownerSenderIsStoredSeparatelyFromTheTriggerPayload() throws Exception {
        perform().andExpect(status().isAccepted());
        assertThat(jdbc.queryForMap("SELECT send_id, send_name FROM message_audio_summary_request"))
                .containsEntry("SEND_ID", "sender-1").containsEntry("SEND_NAME", "발신자");
        assertThat(jdbc.queryForObject("SELECT request_payload FROM message_audio_summary_request", String.class))
                .doesNotContain("sender-1", "msg_send_id", "sendID");
    }

    @Test
    void missingSenderDoesNotPreventAcceptance() throws Exception {
        var response = sourceResponse();
        ((ObjectNode) response.withArray("data").get(0)).remove(List.of("msg_send_id", "msg_send_name"));
        ownerBody = response.toString();
        perform().andExpect(status().isAccepted());
        assertThat(jdbc.queryForMap("SELECT send_id, send_name FROM message_audio_summary_request"))
                .containsEntry("SEND_ID", null).containsEntry("SEND_NAME", null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"msg_send_id", "msg_send_name"})
    void invalidOrInconsistentSenderNeverWritesAcceptanceRows(String field) throws Exception {
        var response = sourceResponse();
        ((ObjectNode) response.withArray("data").get(0)).put(field, 123);
        ownerBody = response.toString();
        assertUnavailableAndEmpty();

        response = sourceResponse();
        var second = ((ObjectNode) response.withArray("data").get(0)).deepCopy().put(field, "different");
        response.withArray("data").add(second);
        ownerBody = response.toString();
        assertUnavailableAndEmpty();
    }

    @Test
    void missingSourceReturns404AndDoesNotWriteAcceptanceRows() throws Exception {
        missingSource = true;
        perform().andExpect(status().isNotFound())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(404));
        assertEmpty();
        assertThat(ownerRequests).extracting(OwnerRequest::sqlName).containsExactly("MSG_INFO");
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 403, 404, 429, 500, 503})
    void ownerHttpFailuresDoNotMeanMissingSourceAndNeverWriteRows(int status) throws Exception {
        ownerStatus = status;
        ownerBody = "upstream internal failure";
        assertUnavailableAndEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "<html>error</html>", "{}",
            "{\"result_code\":\"500\",\"data\":[]}",
            "{\"result_code\":\"100\",\"data\":null}",
            "{\"result_code\":\"100\",\"data\":[{\"msg_key\":\"other\"}]}",
            "{\"result_code\":\"100\",\"data\":[{}]}",
            "{\"result_code\":\"100\",\"data\":[{\"msg_key\":\"message-1\"}]}",
            "{\"result_code\":\"100\",\"data\":[{\"msg_key\":\"message-1\",\"msg_recv_ids\":null}]}",
            "{\"result_code\":\"100\",\"data\":[{\"msg_key\":\"message-1\",\"msg_recv_ids\":123}]}",
            "{\"result_code\":\"100\",\"data\":[{\"msg_key\":\"message-1\",\"msg_recv_ids\":[]}]}"})
    void malformedAndWrongSourceResponsesNeverWriteRows(String body) throws Exception {
        ownerBody = body;
        assertUnavailableAndEmpty();
    }

    @Test
    void ownerTimeoutNeverWritesRows() throws Exception {
        slowOwner = true;
        assertUnavailableAndEmpty();
    }

    @Test
    void tenantOutsideConfiguredOwnerIsRejectedBeforeHttp() throws Exception {
        var body = body(2);
        body.put("tenantId", "other");
        mvc.perform(post(path()).contentType(MediaType.APPLICATION_JSON).content(body.toString()))
                .andExpect(status().isForbidden())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(403));
        assertThat(ownerRequests).isEmpty();
        assertEmpty();
    }

    @Test
    void mixedRecipientsArePersistedOnceAndExcludedVoiceIsNotRequired() throws Exception {
        sourceRecipientIds = "user-0|user-10";
        var body = body(2);
        mvc.perform(post(path()).contentType(MediaType.APPLICATION_JSON).content(body.toString()))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.requiredVoiceType").value("D"))
                .andExpect(jsonPath("$.eligibleRecipientCount").value(1));
        assertThat(ownerRequests).extracting(OwnerRequest::sqlName)
                .containsExactly("MSG_INFO");
        assertThat(ownerRequests).allSatisfy(request -> {
            assertThat(request.messageRef()).isEqualTo("message-1");
            assertThat(request.serviceKey()).isEqualTo("test-key");
            assertThat(request.method()).isEqualTo("POST");
        });
        assertThat(ownerRequests).extracting(OwnerRequest::actingUser).containsExactly("user-0");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_request", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_recipient WHERE eligible", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT reason FROM message_audio_summary_recipient WHERE NOT eligible", String.class))
                .isEqualTo("PERMISSION_DENIED");
        assertThat(jdbc.queryForObject("SELECT request_payload FROM message_audio_summary_request", String.class))
                .doesNotContain("private body").doesNotContain("msg_content");
        mvc.perform(post(path()).contentType(MediaType.APPLICATION_JSON).content(body.toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.outcome").value("EXISTING"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_request", Integer.class)).isEqualTo(1);
    }

    @Test
    void differentRequestIdsReturnTheirOwnIdsAndShareGenerationEvenWithTheSameTrigger() throws Exception {
        var first = body(2).put("requestId", "1111");
        mvc.perform(post(path()).contentType(MediaType.APPLICATION_JSON).content(first.toString()))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.requestId").value("1111"));
        var second = first.deepCopy().put("requestId", "2222");
        mvc.perform(post(path()).contentType(MediaType.APPLICATION_JSON).content(second.toString()))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.outcome").value("CREATED"))
                .andExpect(jsonPath("$.requestId").value("2222"));
        mvc.perform(post(path()).contentType(MediaType.APPLICATION_JSON).content(second.toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.outcome").value("EXISTING"))
                .andExpect(jsonPath("$.requestId").value("2222"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_request", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_generation", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_request_audio", Integer.class)).isEqualTo(4);
    }

    @Test
    void tenDefaultVoiceRecipientsShareOneRequest() throws Exception {
        var body = body(10);
        body.withArray("recipients").forEach(recipient -> ((ObjectNode) recipient).put("voiceType", "D"));
        ((ObjectNode) body.get("audioOptions")).put("voiceType", "D");
        mvc.perform(post(path()).contentType(MediaType.APPLICATION_JSON).content(body.toString()))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.requiredVoiceType").value("D"))
                .andExpect(jsonPath("$.eligibleRecipientCount").value(10));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_request", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_recipient", Integer.class)).isEqualTo(10);
        assertThat(ownerRequests).extracting(OwnerRequest::sqlName).containsExactly("MSG_INFO");
    }

    @Test
    void toCcAndBccRecipientsUseExactIdsWithOneQuery() throws Exception {
        sourceRecipientIds = "|user-0||\r|user-1|user-0|\r|user-2|unrequested|";
        mvc.perform(post(path()).contentType(MediaType.APPLICATION_JSON).content(body(3).toString()))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.requiredVoiceType").value("A"))
                .andExpect(jsonPath("$.eligibleRecipientCount").value(3));
        assertThat(ownerRequests).extracting(OwnerRequest::sqlName).containsExactly("MSG_INFO");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_recipient", Integer.class)).isEqualTo(3);
    }

    @ParameterizedTest
    @ValueSource(strings = {"\r", "\\\r", "\\r"})
    void recipientGroupSeparatorsAllowAcceptanceAndContentPreparation(String separator) throws Exception {
        sourceRecipientIds = "user-0|user-1" + separator + separator;
        var response = sourceResponse();
        ((ObjectNode) response.withArray("data").get(0)).put("msg_srh_contents", "summary body");
        ownerBody = response.toString();

        mvc.perform(post(path()).contentType(MediaType.APPLICATION_JSON).content(body(2).toString()))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.eligibleRecipientCount").value(2));
        assertThat(source.findContent("ucware", "message-1", List.of("user-0", "user-1")).body())
                .isEqualTo("summary body");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "user-01|user-10", "||\r|"})
    void noExactRecipientMatchDoesNotCreateRequest(String recipients) throws Exception {
        sourceRecipientIds = recipients;
        perform().andExpect(status().isOk()).andExpect(jsonPath("$.reason").value("NO_ELIGIBLE_RECIPIENTS"));
        assertThat(ownerRequests).extracting(OwnerRequest::sqlName).containsExactly("MSG_INFO");
        assertEmpty();
    }

    @Test
    void repeatedJoinRowsDoNotRequireExtraQueriesOrDuplicateRecipients() throws Exception {
        var response = sourceResponse();
        var data = response.withArray("data");
        data.add(data.get(0).deepCopy());
        ownerBody = response.toString();
        perform().andExpect(status().isAccepted()).andExpect(jsonPath("$.eligibleRecipientCount").value(2));
        assertThat(ownerRequests).extracting(OwnerRequest::sqlName).containsExactly("MSG_INFO");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_recipient", Integer.class)).isEqualTo(2);
    }

    @Test
    void inconsistentRecipientListsAcrossJoinRowsNeverWriteRows() throws Exception {
        var response = sourceResponse();
        response.withArray("data").addObject().put("msg_key", "message-1").put("msg_recv_ids", "someone-else");
        ownerBody = response.toString();
        assertUnavailableAndEmpty();
    }

    @Test
    void recalledSourceDoesNotCreateRequest() throws Exception {
        var response = sourceResponse();
        ((ObjectNode) response.withArray("data").get(0)).put("retrieved_flag", "Y");
        ownerBody = response.toString();
        perform().andExpect(status().isOk()).andExpect(jsonPath("$.reason").value("NO_ELIGIBLE_RECIPIENTS"));
        assertThat(ownerRequests).extracting(OwnerRequest::sqlName).containsExactly("MSG_INFO");
        assertEmpty();
    }

    @Test
    void logsOwnerResultAndRecipientCountsWithoutPrivateResponseFields(CapturedOutput output) throws Exception {
        sourceRecipientIds = "user-0\ruser-1";
        var response = sourceResponse();
        ((ObjectNode) response.withArray("data").get(0))
                .put("msg_subject", "confidential-subject-sentinel")
                .put("msg_content", "confidential-body-sentinel")
                .put("encrypt_key", "confidential-encryption-sentinel");
        ownerBody = response.toString();
        perform().andExpect(status().isAccepted());
        assertThat(output.getOut()).contains("his_note MSG_INFO response. messageRef=message-1, httpStatus=200, resultCode=100, rowCount=1")
                .contains("sourceRecipientCount=2, requestedRecipientCount=2, matchedRecipientCount=2, recalled=false")
                .contains("his_note MSG_INFO data.").contains("msg_recv_ids").contains("retrieved_flag")
                .doesNotContain("confidential-subject-sentinel", "confidential-body-sentinel", "confidential-encryption-sentinel")
                .doesNotContain("user-0\ruser-1");
    }

    @Test
    void logsHttpFailureWithoutUpstreamErrorBody(CapturedOutput output) throws Exception {
        ownerStatus = 503;
        ownerBody = "confidential-upstream-error-sentinel";
        assertUnavailableAndEmpty();
        assertThat(output.getOut()).contains("his_note MSG_INFO response. messageRef=message-1, httpStatus=503")
                .doesNotContain("confidential-upstream-error-sentinel");
    }

    @Test
    void userPolicyOutageDoesNotCreateRequest() throws Exception {
        userPolicyUnavailable = true;
        assertUnavailableAndEmpty();
    }

    @Test
    void disabledGlobalPolicyDoesNotCreateRequest() throws Exception {
        globalEnabled = false;
        perform().andExpect(status().isOk()).andExpect(jsonPath("$.outcome").value("REJECTED"));
        assertEmpty();
    }

    private org.springframework.test.web.servlet.ResultActions perform() throws Exception {
        return mvc.perform(post(path()).contentType(MediaType.APPLICATION_JSON).content(body(2).toString()));
    }

    private void assertUnavailableAndEmpty() throws Exception {
        perform().andExpect(status().isServiceUnavailable())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.title").value("Service Unavailable"))
                .andExpect(jsonPath("$.status").value(503));
        assertEmpty();
    }

    private void assertEmpty() {
        for (String table : List.of("request", "recipient", "identity")) {
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_audio_summary_" + table, Integer.class)).isZero();
        }
    }

    private ObjectNode body(int recipientCount) {
        var body = mapper.createObjectNode();
        body.put("requestId", "request-1").put("triggerId", "trigger-1").put("tenantId", "ucware")
                .put("triggerType", "LABEL_MATCHED");
        body.putObject("sourceRef").put("type", "MESSAGE").put("ref", "message-1");
        var recipients = body.putArray("recipients");
        for (int i = 0; i < recipientCount; i++) {
            var recipient = recipients.addObject().put("userId", "user-" + i).put("voiceType", i == 0 ? "D" : "S");
            recipient.putArray("matchedLabelIds").add("label-1");
            recipient.putArray("eligibleLabelIds").add("label-1");
        }
        body.putObject("audioOptions").put("voiceType", "A");
        Instant now = repository.currentTime();
        return body.put("occurredAt", now.toString()).put("expiresAt", now.plusSeconds(300).toString());
    }

    private void handleOwner(HttpExchange exchange) throws java.io.IOException {
        var body = mapper.readTree(exchange.getRequestBody());
        String sql = body.path("sqlName").asText();
        String user = exchange.getRequestHeaders().getFirst("X-Acting-User-Id");
        ownerRequests.add(new OwnerRequest(sql, body.path("msgKey").asText(), user,
                exchange.getRequestHeaders().getFirst("X-Service-Key"), exchange.getRequestMethod()));
        if (slowOwner) {
            try { Thread.sleep(350); } catch (InterruptedException exception) { Thread.currentThread().interrupt(); }
        }
        String response = ownerBody != null ? ownerBody : missingSource
                ? "{\"result_code\":\"100\",\"data\":[]}"
                : sourceResponse().toString();
        byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        try {
            exchange.sendResponseHeaders(ownerStatus, bytes.length);
            exchange.getResponseBody().write(bytes);
        } finally {
            exchange.close();
        }
    }

    private ObjectNode sourceResponse() {
        var response = mapper.createObjectNode().put("result_code", "100");
        response.putArray("data").addObject().put("msg_key", "message-1")
                .put("msg_recv_ids", sourceRecipientIds).put("retrieved_flag", "N")
                .put("msg_send_id", "sender-1").put("msg_send_name", "발신자")
                .put("msg_content", "private body");
        return response;
    }

    private String path() { return "/api/v1/message-audio-summaries/label-triggered"; }

    private record OwnerRequest(String sqlName, String messageRef, String actingUser, String serviceKey, String method) {
    }
}
