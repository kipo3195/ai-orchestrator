package com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.scheduling;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryExecutionService;
import com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.config.AudioSummaryAiProperties;

@Component
@ConditionalOnProperty(prefix = "omni-ai.message-audio-summary", name = "enabled", havingValue = "true")
public class AudioSummaryExecutionWorker {
    private final AudioSummaryExecutionService service;
    private final AudioSummaryAiProperties properties;

    public AudioSummaryExecutionWorker(AudioSummaryExecutionService service, AudioSummaryAiProperties properties) {
        this.service = service;
        this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${omni-ai.message-audio-summary.sweep-interval:30s}",
            scheduler = "audioSummaryTaskScheduler")
    public void run() {
        // Normal execution is submitted after commit; this path recovers missed or uncertain work.
        service.reconcile(properties.batchSize());
        service.dispatchPending(properties.batchSize());
    }
}
