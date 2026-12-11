package com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.scheduling;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import com.ucware.ai_orchestrator.global.infrastructure.http.ClientIngressProperties;
import com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryReadyNotificationService;
import com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.config.AudioSummaryIngressProperties;

@Component
@ConditionalOnProperty(prefix = "client-ingress.message-audio-summary", name = "enabled", havingValue = "true")
public class AudioSummaryReadyNotificationWorker {
    private final AudioSummaryReadyNotificationService service;
    private final AudioSummaryIngressProperties properties;

    public AudioSummaryReadyNotificationWorker(AudioSummaryReadyNotificationService service,
            AudioSummaryIngressProperties properties, ClientIngressProperties ingress) {
        if (properties.claimDuration().compareTo(ingress.connectTimeout().plus(ingress.requestTimeout())) <= 0) {
            throw new IllegalArgumentException("Audio summary claim duration must exceed Client Ingress timeouts");
        }
        this.service = service;
        this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${client-ingress.message-audio-summary.sweep-interval:1s}",
            scheduler = "audioSummaryNotificationTaskScheduler")
    public void run() {
        service.dispatch(properties.batchSize(), properties.claimDuration(), properties.retryDelay());
    }
}
