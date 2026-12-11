package com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.client;

import static com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryRequestException.Reason.*;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ucware.ai_orchestrator.global.infrastructure.http.ServiceApiKeyProperties;
import com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryRequestException;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummarySourceQuery;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryExecutionGateway;
import com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.config.AudioSummaryQueryProperties;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.TestAudioSummarySource;

@Component("messageOwnerAudioSummarySourceQuery")
@ConditionalOnProperty(prefix = "message-audio-summary.message-query", name = "base-url")
public class WebSocketServiceAudioSummarySourceQuery implements AudioSummarySourceQuery {

    private static final Logger logger = LoggerFactory.getLogger(WebSocketServiceAudioSummarySourceQuery.class);

    private final AudioSummaryQueryProperties properties;
    private final ObjectMapper objectMapper;
    private final ServiceApiKeyProperties.ApiKey apiKey;
    private final HttpClient httpClient;
    private final URI queryUri;

    public WebSocketServiceAudioSummarySourceQuery(AudioSummaryQueryProperties properties,
            ObjectMapper objectMapper, ServiceApiKeyProperties apiKeys) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.apiKey = apiKeys.ws();
        this.queryUri = properties.queryUri();
        this.httpClient = HttpClient.newBuilder().connectTimeout(properties.connectTimeout()).build();
    }

    @Override
    public Optional<SourceAccess> findMessage(String tenantId, String messageRef, List<String> recipientIds) {
        if (!properties.tenantId().equals(tenantId)) {
            throw new AudioSummaryRequestException(TENANT_NOT_ALLOWED);
        }
        if (recipientIds.isEmpty()) {
            throw new IllegalArgumentException("At least one recipient is required");
        }
        JsonNode messages = queryMessage(messageRef, recipientIds.get(0));
        if (messages.isEmpty()) {
            return Optional.empty();
        }
        Set<String> sourceRecipients = readRecipientIds(messages.get(0), messageRef);
        String sendId = readSenderField(messages.get(0), "msg_send_id", 100);
        String sendName = readSenderField(messages.get(0), "msg_send_name", 255);
        boolean recalled = false;
        for (JsonNode message : messages) {
            if (!sourceRecipients.equals(readRecipientIds(message, messageRef))) {
                logger.warn("his_note MSG_INFO rejected. messageRef={}, reason=INCONSISTENT_RECIPIENT_LIST", messageRef);
                throw new AudioSummaryRequestException(SOURCE_UNAVAILABLE);
            }
            if (!Objects.equals(sendId, readSenderField(message, "msg_send_id", 100))
                    || !Objects.equals(sendName, readSenderField(message, "msg_send_name", 255))) {
                logger.warn("his_note MSG_INFO rejected. messageRef={}, reason=INCONSISTENT_SENDER", messageRef);
                throw new AudioSummaryRequestException(SOURCE_UNAVAILABLE);
            }
            recalled |= "Y".equals(message.path("retrieved_flag").asText());
        }
        long matchedCount = recipientIds.stream().filter(sourceRecipients::contains).count();
        logger.info("his_note MSG_INFO recipients. messageRef={}, sourceRecipientCount={}, "
                        + "requestedRecipientCount={}, matchedRecipientCount={}, recalled={}",
                messageRef, sourceRecipients.size(), recipientIds.size(), matchedCount, recalled);
        return Optional.of(new SourceAccess(tenantId, messageRef, recalled ? Set.of() : sourceRecipients, sendId, sendName));
    }

    private String readSenderField(JsonNode row, String field, int maxLength) {
        JsonNode value = row.path(field);
        if (value.isMissingNode() || value.isNull()) { return null; }
        if (!value.isTextual() || value.textValue().length() > maxLength) {
            throw new AudioSummaryRequestException(SOURCE_UNAVAILABLE);
        }
        return value.textValue().isBlank() ? null : value.textValue();
    }

    private Set<String> readRecipientIds(JsonNode message, String messageRef) {
        JsonNode value = message.path("msg_recv_ids");
        if (!value.isTextual()) {
            logger.warn("his_note MSG_INFO rejected. messageRef={}, reason=INVALID_RECIPIENT_FIELD, fieldType={}",
                    messageRef, value.getNodeType());
            throw new AudioSummaryRequestException(SOURCE_UNAVAILABLE);
        }
        Set<String> recipients = new HashSet<>();
        // The owner stores TO/CC/BCC groups separated by CR, and IDs within each group by '|'.
        // Some responses prefix CR with a backslash or store it as the literal sequence '\r'.
        String recipientIds = value.textValue().replace("\\\r", "\r").replace("\\r", "\r");
        for (String userId : recipientIds.split("[|\\r]")) {
            if (!userId.isEmpty()) {
                recipients.add(userId);
            }
        }
        return recipients;
    }

    @Override
    public AudioSummaryExecutionGateway.Message findContent(String tenantId, String messageRef,
            List<String> recipientIds) {
        if (!properties.tenantId().equals(tenantId)) {
            throw new AudioSummaryRequestException(TENANT_NOT_ALLOWED);
        }
        if (recipientIds.isEmpty()) {
            throw new IllegalArgumentException("At least one recipient is required");
        }
        JsonNode rows = queryMessage(messageRef, recipientIds.get(0));
        if (rows.isEmpty()) {
            throw new AudioSummaryRequestException(SOURCE_NOT_FOUND);
        }
        JsonNode first = rows.get(0);
        Set<String> recipients = readRecipientIds(first, messageRef);
        if (!recipients.containsAll(recipientIds)) {
            throw new AudioSummaryRequestException(SOURCE_UNAVAILABLE);
        }
        JsonNode body = first.path(properties.bodyField());
        JsonNode subject = first.path(properties.subjectField());
        if (!body.isTextual() || body.textValue().isBlank()
                || (!subject.isMissingNode() && !subject.isNull() && !subject.isTextual())) {
            throw new AudioSummaryRequestException(SOURCE_UNAVAILABLE);
        }
        for (JsonNode row : rows) {
            if ("Y".equals(row.path("retrieved_flag").asText())
                    || !recipients.equals(readRecipientIds(row, messageRef))
                    || !body.equals(row.path(properties.bodyField()))
                    || !subject.equals(row.path(properties.subjectField()))) {
                throw new AudioSummaryRequestException(SOURCE_UNAVAILABLE);
            }
        }
        return new AudioSummaryExecutionGateway.Message(messageRef, subject.isTextual() ? subject.textValue() : null,
                body.textValue(), properties.bodyFormat());
    }

    private JsonNode queryMessage(String messageRef, String actingUserId) {
        // Pending test work must never fall back to Message owner after the test API is disabled.
        if (TestAudioSummarySource.isTest(messageRef)) {
            throw new AudioSummaryRequestException(SOURCE_UNAVAILABLE);
        }
        long startedAt = System.nanoTime();
        try {
            HttpRequest request = apiKey.applyTo(HttpRequest.newBuilder(queryUri)
                    .timeout(properties.requestTimeout())
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .header("X-Acting-User-Id", actingUserId))
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(
                            Map.of("sqlName", "MSG_INFO", "msgKey", messageRef))))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                logger.warn("his_note MSG_INFO response. messageRef={}, httpStatus={}, elapsedMs={}",
                        messageRef, response.statusCode(), elapsedMillis(startedAt));
                throw new AudioSummaryRequestException(SOURCE_UNAVAILABLE);
            }
            JsonNode body = objectMapper.readTree(response.body());
            JsonNode data = body == null ? null : body.path("data");
            logger.info("his_note MSG_INFO response. messageRef={}, httpStatus={}, resultCode={}, rowCount={}, elapsedMs={}",
                    messageRef, response.statusCode(), body == null ? "MISSING" : logValue(body.path("result_code")),
                    data != null && data.isArray() ? data.size() : -1, elapsedMillis(startedAt));
            logFirstRow(messageRef, data);
            if (body == null || !"100".equals(body.path("result_code").asText())
                    || !body.path("data").isArray()) {
                logger.warn("his_note MSG_INFO rejected. messageRef={}, reason=INVALID_RESPONSE_CONTRACT", messageRef);
                throw new AudioSummaryRequestException(SOURCE_UNAVAILABLE);
            }
            // MSG_INFO can return multiple rows for the same source's recipient records.
            for (JsonNode row : body.path("data")) {
                if (!row.path("msg_key").isTextual() || !messageRef.equals(row.path("msg_key").asText())) {
                    logger.warn("his_note MSG_INFO rejected. messageRef={}, reason=SOURCE_KEY_MISMATCH", messageRef);
                    throw new AudioSummaryRequestException(SOURCE_UNAVAILABLE);
                }
            }
            return body.path("data");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            logger.warn("his_note MSG_INFO failed. messageRef={}, errorType={}, elapsedMs={}",
                    messageRef, exception.getClass().getSimpleName(), elapsedMillis(startedAt));
            throw new AudioSummaryRequestException(SOURCE_UNAVAILABLE, exception);
        } catch (IOException | IllegalArgumentException exception) {
            logger.warn("his_note MSG_INFO failed. messageRef={}, errorType={}, elapsedMs={}",
                    messageRef, exception.getClass().getSimpleName(), elapsedMillis(startedAt));
            throw new AudioSummaryRequestException(SOURCE_UNAVAILABLE, exception);
        }
    }

    private void logFirstRow(String messageRef, JsonNode data) {
        if (!logger.isDebugEnabled() || data == null || !data.isArray() || data.isEmpty()) {
            return;
        }
        // Only these diagnostic fields are logged; JSON encoding escapes CR and other control characters.
        var firstRow = objectMapper.createObjectNode();
        for (String field : List.of("msg_key", "msg_recv_ids", "retrieved_flag")) {
            firstRow.put(field, logValue(data.get(0).path(field)));
        }
        logger.debug("his_note MSG_INFO data. messageRef={}, firstRow={}", messageRef, firstRow);
    }

    private String logValue(JsonNode value) {
        if (!value.isTextual()) {
            return "<" + value.getNodeType().name() + ">";
        }
        String text = value.textValue();
        String bounded = text.length() > 1024 ? text.substring(0, 1024) + "[truncated]" : text;
        return bounded.replace("\r", "\\r").replace("\n", "\\n");
    }

    private long elapsedMillis(long startedAt) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
    }
}
