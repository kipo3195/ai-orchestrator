package com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("client-ingress.message-audio-summary")
public record AudioSummaryIngressProperties(Duration retryDelay, Duration claimDuration, int batchSize) {
    public AudioSummaryIngressProperties {
        retryDelay = retryDelay == null ? Duration.ofSeconds(30) : retryDelay;
        claimDuration = claimDuration == null ? Duration.ofSeconds(30) : claimDuration;
        batchSize = batchSize == 0 ? 20 : batchSize;
        if (retryDelay.isNegative() || retryDelay.isZero()
                || claimDuration.isNegative() || claimDuration.isZero() || batchSize < 1) {
            throw new IllegalArgumentException("Invalid audio summary Ingress configuration");
        }
    }
}
