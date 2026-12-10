package com.ucware.ai_orchestrator.messageaudiosummary.application;

import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest.SourceRef;

/** A committed source may have queued voice generations ready to execute. */
public record AudioSummaryWorkAvailable(String tenantId, SourceRef source) {
}
