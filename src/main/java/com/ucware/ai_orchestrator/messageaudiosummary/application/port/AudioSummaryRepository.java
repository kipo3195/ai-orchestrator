package com.ucware.ai_orchestrator.messageaudiosummary.application.port;

import java.time.Instant;
import java.util.List;

import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryLifecycle;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryGeneration;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryLifecycle.RecipientAssessment;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryVoiceType;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest;

public interface AudioSummaryRepository {
    Instant currentTime();

    CreationResult create(LabelTriggeredAudioSummaryRequest request,
            AudioSummaryVoiceType requiredVoiceType, List<RecipientAssessment> recipients);

    record CreationResult(boolean created, AudioSummaryLifecycle lifecycle, List<GenerationResolution> generations) {
        public CreationResult {
            generations = List.copyOf(generations);
        }
    }

    record GenerationResolution(AudioSummaryGeneration generation, Resolution resolution) {
    }

    enum Resolution {
        CREATED, WAITING, REUSED
    }
}
