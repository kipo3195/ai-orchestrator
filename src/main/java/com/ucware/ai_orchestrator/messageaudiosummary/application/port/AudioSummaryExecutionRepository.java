package com.ucware.ai_orchestrator.messageaudiosummary.application.port;

import java.util.List;
import java.util.Optional;

import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryExecutionResult;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryVoiceType;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest.SourceRef;

public interface AudioSummaryExecutionRepository {
    List<Pending> pending(int limit);
    List<Pending> pending(String tenantId, SourceRef source);
    Optional<AudioSummaryExecutionGateway.Command> prepare(Pending pending, AudioSummaryExecutionGateway.Message message);
    List<AudioSummaryExecutionGateway.Command> running(int limit);
    boolean apply(String tenantId, AudioSummaryExecutionResult result);
    boolean beginPoll(String tenantId, String executionId, int maxPollAttempts);
    void failExhausted(String tenantId, String executionId, int maxPollAttempts);
    void postponePending(Pending pending);

    record Pending(String tenantId, String generationId, SourceRef source, AudioSummaryVoiceType voiceType,
            String specificationVersion, String requestId, List<String> recipientIds) {
        public Pending { recipientIds = List.copyOf(recipientIds); }
    }
}
