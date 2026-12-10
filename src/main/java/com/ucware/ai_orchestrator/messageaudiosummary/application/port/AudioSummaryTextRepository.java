package com.ucware.ai_orchestrator.messageaudiosummary.application.port;

import java.time.Instant;
import java.util.Optional;

import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryText;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest.SourceRef;

public interface AudioSummaryTextRepository {

    // The source must already have an accepted audio-summary request.
    Acquisition acquire(String tenantId, SourceRef source, String specificationVersion);

    Optional<AudioSummaryText> findReusable(String tenantId, SourceRef source, String specificationVersion);

    boolean start(String tenantId, String summaryId, String executionId);

    boolean complete(String tenantId, String summaryId, String executionId, String text, Instant validUntil);

    boolean fail(String tenantId, String summaryId, String executionId);

    record Acquisition(AudioSummaryText summary, Resolution resolution) {
    }

    enum Resolution { CREATED, WAITING, REUSED }
}
