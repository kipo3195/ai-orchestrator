package com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.config;

import java.net.URI;
import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("omni-ai.message-audio-summary")
public record AudioSummaryAiProperties(URI baseUrl, String startPath, String statusPath,
        Duration connectTimeout, Duration requestTimeout, int batchSize) {
    public AudioSummaryAiProperties {
        startPath = startPath == null || startPath.isBlank() ? "/ai/v1/message-audio-summary/generate" : startPath;
        statusPath = statusPath == null || statusPath.isBlank()
                ? "/ai/v1/message-audio-summary/executions/{executionId}" : statusPath;
        connectTimeout = connectTimeout == null ? Duration.ofSeconds(3) : connectTimeout;
        requestTimeout = requestTimeout == null ? Duration.ofSeconds(5) : requestTimeout;
        batchSize = batchSize == 0 ? 20 : batchSize;
        if (!statusPath.contains("{executionId}") || connectTimeout.isNegative() || connectTimeout.isZero()
                || requestTimeout.isNegative() || requestTimeout.isZero() || batchSize < 1) {
            throw new IllegalArgumentException("Invalid audio summary Omni configuration");
        }
    }

    public URI uri(String path) {
        if (baseUrl == null) {
            throw new IllegalStateException("Omni audio summary base URL is required");
        }
        return URI.create(baseUrl.toString().replaceAll("/+$", "") + (path.startsWith("/") ? path : "/" + path));
    }
}
