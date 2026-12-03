package com.ucware.ai_orchestrator.messageaudiosummary.domain;

import java.time.Instant;
import java.util.List;

public record AudioSummaryLifecycle(
        LabelTriggeredAudioSummaryRequest request,
        Status status,
        AudioSummaryVoiceType requiredVoiceType,
        List<RecipientAssessment> recipients,
        Instant createdAt) {

    public AudioSummaryLifecycle {
        recipients = List.copyOf(recipients);
    }

    public enum Status {
        DETECTED
    }

    public record RecipientAssessment(String userId, boolean eligible, String reason) {
    }
}
