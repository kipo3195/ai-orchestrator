package com.ucware.ai_orchestrator.messageaudiosummary.application;

import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest;

public interface HandleLabelTriggeredAudioSummary {
    AudioSummaryOperationResult handle(LabelTriggeredAudioSummaryRequest request);
}
