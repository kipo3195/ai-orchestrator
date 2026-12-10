package com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.client;

import java.io.IOException;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ucware.ai_orchestrator.global.infrastructure.http.ServiceApiKeyProperties;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryExecutionGateway;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryExecutionResult;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryExecutionResult.Status;
import com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.config.AudioSummaryAiProperties;

@Component
@ConditionalOnProperty(prefix = "omni-ai.message-audio-summary", name = "enabled", havingValue = "true")
public class OmniAiAudioSummaryClient implements AudioSummaryExecutionGateway {
    private final AudioSummaryAiProperties properties;
    private final ObjectMapper mapper;
    private final ServiceApiKeyProperties.ApiKey apiKey;
    private final HttpClient http;

    public OmniAiAudioSummaryClient(AudioSummaryAiProperties properties, ObjectMapper mapper,
            ServiceApiKeyProperties keys) {
        this.properties = properties;
        this.mapper = mapper;
        this.apiKey = keys.ai();
        this.http = HttpClient.newBuilder().connectTimeout(properties.connectTimeout()).build();
    }

    @Override
    public AudioSummaryExecutionResult start(Command command) {
        try {
            var request = builder(properties.startPath(), command.tenantId())
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(command))).build();
            var response = send(request);
            if (response.statusCode() == 400 || response.statusCode() == 422 || response.statusCode() == 409) {
                return new AudioSummaryExecutionResult(command.executionId(), Command.TASK_TYPE,
                        Command.CONTRACT_VERSION, Status.FAILED, null,
                        response.statusCode() == 409 ? "AI_EXECUTION_CONFLICT" : "AI_EXECUTION_REQUEST_INVALID");
            }
            return read(response, command.executionId());
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Cannot serialize Omni audio summary input", exception);
        }
    }

    @Override
    public AudioSummaryExecutionResult status(String tenantId, String executionId) {
        String encoded = URLEncoder.encode(executionId, StandardCharsets.UTF_8).replace("+", "%20");
        var response = send(builder(properties.statusPath().replace("{executionId}", encoded), tenantId).GET().build());
        return response.statusCode() == 404
                ? new AudioSummaryExecutionResult(executionId, Command.TASK_TYPE, Command.CONTRACT_VERSION,
                        Status.NOT_FOUND, null, null)
                : read(response, executionId);
    }

    private HttpRequest.Builder builder(String path, String tenantId) {
        return apiKey.applyTo(HttpRequest.newBuilder(properties.uri(path)).timeout(properties.requestTimeout())
                .header("Content-Type", "application/json").header("Accept", "application/json")
                .header("X-Tenant-Id", tenantId));
    }

    private HttpResponse<String> send(HttpRequest request) {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Omni audio summary request interrupted", exception);
        } catch (IOException exception) {
            throw new IllegalStateException("Omni audio summary request uncertain", exception);
        }
    }

    private AudioSummaryExecutionResult read(HttpResponse<String> response, String executionId) {
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IllegalStateException("Omni audio summary HTTP " + response.statusCode());
        }
        try {
            var result = mapper.readValue(response.body(), AudioSummaryExecutionResult.class);
            if (result == null || !executionId.equals(result.executionId())
                    || !Command.TASK_TYPE.equals(result.taskType())
                    || result.contractVersion() != Command.CONTRACT_VERSION || result.status() == null) {
                throw new IllegalStateException("Omni audio summary response correlation mismatch");
            }
            return result;
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Invalid Omni audio summary response", exception);
        }
    }
}
