package com.ucware.ai_orchestrator.messageaudiosummary.application;

import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryReadyNotificationGateway;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryReadyNotificationRepository;

@Service
@ConditionalOnProperty(prefix = "client-ingress.message-audio-summary", name = "enabled", havingValue = "true")
public class AudioSummaryReadyNotificationService {
    private static final Logger logger = LoggerFactory.getLogger(AudioSummaryReadyNotificationService.class);
    private final AudioSummaryReadyNotificationRepository repository;
    private final AudioSummaryReadyNotificationGateway gateway;

    public AudioSummaryReadyNotificationService(AudioSummaryReadyNotificationRepository repository,
            AudioSummaryReadyNotificationGateway gateway) {
        this.repository = repository;
        this.gateway = gateway;
    }

    public void dispatch(int limit, Duration lease, Duration retryDelay) {
        // Claim one at a time so a batch of slow HTTP requests cannot exhaust later claims' leases.
        for (int i = 0; i < limit; i++) {
            var claims = repository.claim(1, lease);
            if (claims.isEmpty()) { return; }
            var claim = claims.get(0);
            try {
                gateway.notifyReady(claim.notification());
                repository.accepted(claim);
            } catch (RuntimeException exception) {
                repository.retry(claim, retryDelay);
                logger.warn("Audio summary Ingress notification remains pending. deliveryId={}, errorType={}",
                        claim.notification().deliveryId(), exception.getClass().getSimpleName());
            }
        }
    }
}
