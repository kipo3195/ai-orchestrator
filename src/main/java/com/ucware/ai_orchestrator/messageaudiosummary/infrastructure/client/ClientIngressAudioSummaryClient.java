package com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.client;

import java.io.IOException;
import com.ucware.ai_orchestrator.global.infrastructure.http.ClientIngressProperties;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryReadyNotificationGateway;

@Component
@ConditionalOnProperty(prefix = "client-ingress.message-audio-summary", name = "enabled", havingValue = "true")
public class ClientIngressAudioSummaryClient implements AudioSummaryReadyNotificationGateway {
    private static final Logger logger = LoggerFactory.getLogger(ClientIngressAudioSummaryClient.class);
    private final ClientIngressProperties properties;
    private final ObjectMapper mapper;
    private final HttpClient http;
    private final URI uri;

    public ClientIngressAudioSummaryClient(ClientIngressProperties properties, ObjectMapper mapper) {
        this.properties = properties;
        this.mapper = mapper;
        String deliveryPath = properties.deliveryPath().replaceAll("/+$", "");
        this.uri = properties.uri((deliveryPath.startsWith("/") ? deliveryPath : "/" + deliveryPath)
                + "/message-audio-summary/ready-notifications");
        this.http = HttpClient.newBuilder().connectTimeout(properties.connectTimeout()).build();
    }

    @Override
    public void notifyReady(Notification notification) {
        long startedAt = System.nanoTime();
        var body = mapper.createObjectNode().put("type", "MESSAGE_AUDIO_READY");
        var data = body.putObject("data").put("schema_version", 2)
                .put("tenant_id", notification.tenantId()).put("voice_type", notification.voiceType().name())
                .put("delivery_id", notification.deliveryId()).put("message_ref", notification.messageRef())
                .put("audio_ref", notification.audioRef()).put("expires_at", notification.expiresAt().toString());
        var users = data.putArray("user_ids");
        notification.userIds().forEach(users::add);
        data.put("lifecycle_id", notification.lifecycleId())
                .put("event_id", notification.eventId()).put("revision", notification.revision())
                .put("state", clientState(notification.state())).put("occurred_at", notification.occurredAt().toString());
        if (notification.sendId() != null) { data.put("sendID", notification.sendId()); }
        if (notification.sendName() != null) { data.put("sendName", notification.sendName()); }
        var request = properties.apiKey().applyTo(HttpRequest.newBuilder(uri))
                .timeout(properties.requestTimeout()).header("Content-Type", "application/json")
                .header("Accept", "application/json").header("X-Tenant-Id", notification.tenantId())
                .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
        logger.info("Audio summary Ingress request. deliveryId={}, method=POST, url={}, voiceType={}, recipientCount={}",
                notification.deliveryId(), uri, notification.voiceType(), notification.userIds().size());
        try {
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            logger.info("Audio summary Ingress response. deliveryId={}, url={}, httpStatus={}, elapsedMs={}",
                    notification.deliveryId(), uri, response.statusCode(), elapsedMillis(startedAt));
            if (response.statusCode() != 202) {
                logger.warn("Audio summary Ingress rejected. deliveryId={}, reason=UNEXPECTED_HTTP_STATUS, expectedStatus=202",
                        notification.deliveryId());
                throw new IllegalStateException("Client Ingress HTTP " + response.statusCode());
            }
            var receipt = mapper.readTree(response.body());
            if (receipt == null || !notification.deliveryId().equals(receipt.path("delivery_id").asText())
                    || !"ACCEPTED".equals(receipt.path("status").asText())) {
                logger.warn("Audio summary Ingress rejected. deliveryId={}, reason=INVALID_ACCEPTANCE_RECEIPT",
                        notification.deliveryId());
                throw new IllegalStateException("Invalid Client Ingress acceptance receipt");
            }
            logger.info("Audio summary Ingress accepted. deliveryId={}", notification.deliveryId());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            logFailure(notification, "INTERRUPTED", exception, startedAt);
            throw new IllegalStateException("Client Ingress notification interrupted", exception);
        } catch (JsonProcessingException exception) {
            logFailure(notification, "INVALID_RESPONSE_JSON", exception, startedAt);
            throw new IllegalStateException("Invalid Client Ingress acceptance receipt", exception);
        } catch (IOException exception) {
            logFailure(notification, "TRANSPORT_FAILURE", exception, startedAt);
            throw new IllegalStateException("Client Ingress notification uncertain", exception);
        }
    }

    private String clientState(String state) {
        return switch (state) {
            case "READY" -> "AUDIO_READY";
            default -> throw new IllegalArgumentException("Unsupported audio summary notification state");
        };
    }

    private void logFailure(Notification notification, String reason, Exception exception, long startedAt) {
        Throwable cause = exception;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        // Exception messages and stack traces can include response bodies; log only exception types.
        logger.warn("Audio summary Ingress failed. deliveryId={}, url={}, reason={}, errorType={}, causeType={}, elapsedMs={}",
                notification.deliveryId(), uri, reason, exception.getClass().getSimpleName(),
                cause.getClass().getSimpleName(), elapsedMillis(startedAt));
    }

    private long elapsedMillis(long startedAt) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
    }
}
