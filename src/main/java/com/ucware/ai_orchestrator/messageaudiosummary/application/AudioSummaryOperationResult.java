package com.ucware.ai_orchestrator.messageaudiosummary.application;

import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryLifecycle;

public record AudioSummaryOperationResult(
    Outcome outcome,
    String reason,
    AudioSummaryLifecycle lifecycle) {

     public enum Outcome {
        REJECTED,
        CREATED,
        EXISTING,
        UPDATED
    }

    public static AudioSummaryOperationResult rejected(String reason) {
        return new AudioSummaryOperationResult(Outcome.REJECTED, reason, null);
    }

    public static AudioSummaryOperationResult created(AudioSummaryLifecycle lifecycle) {
        return new AudioSummaryOperationResult(Outcome.CREATED, null, lifecycle);
    }

    public static AudioSummaryOperationResult existing(AudioSummaryLifecycle lifecycle) {
        return new AudioSummaryOperationResult(Outcome.EXISTING, null, lifecycle);
    }

    public static AudioSummaryOperationResult updated(AudioSummaryLifecycle lifecycle) {
        return new AudioSummaryOperationResult(Outcome.UPDATED, null, lifecycle);
    }
    
}
