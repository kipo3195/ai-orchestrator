package com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("client-ingress.message-audio-summary")
public record AudioSummaryIngressProperties(Duration claimDuration, int batchSize) {
    public AudioSummaryIngressProperties {
        claimDuration = claimDuration == null ? Duration.ofSeconds(30) : claimDuration;
        batchSize = batchSize == 0 ? 20 : batchSize;
        if (claimDuration.isNegative() || claimDuration.isZero() || batchSize < 1) {
            throw new IllegalArgumentException("Invalid audio summary Ingress configuration");
        }
    }
}
