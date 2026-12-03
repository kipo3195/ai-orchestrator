package com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.config;

import java.net.URI;
import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "message-audio-summary.message-query")
public record AudioSummaryQueryProperties(
        URI baseUrl, String path, String tenantId, Duration connectTimeout, Duration requestTimeout) {

    public AudioSummaryQueryProperties {
        path = path == null || path.isBlank() ? "/rest/his_note" : path;
        connectTimeout = connectTimeout == null ? Duration.ofSeconds(3) : connectTimeout;
        requestTimeout = requestTimeout == null ? Duration.ofSeconds(5) : requestTimeout;
        if (connectTimeout.isNegative() || connectTimeout.isZero()
                || requestTimeout.isNegative() || requestTimeout.isZero()) {
            throw new IllegalArgumentException("Message audio summary query timeouts must be positive");
        }
        if (baseUrl != null && (tenantId == null || tenantId.isBlank())) {
            throw new IllegalArgumentException("Message audio summary owner tenant-id must be configured");
        }
    }

    public URI queryUri() {
        if (baseUrl == null) {
            throw new IllegalStateException("Message audio summary owner base-url must be configured");
        }
        return URI.create(baseUrl.toString().replaceAll("/+$", "") + (path.startsWith("/") ? path : "/" + path));
    }
}
