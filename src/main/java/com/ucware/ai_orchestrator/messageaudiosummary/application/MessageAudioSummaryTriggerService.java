package com.ucware.ai_orchestrator.messageaudiosummary.application;

import static com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryRequestException.Reason.*;

import java.util.ArrayList;
import java.util.List;

import org.springframework.stereotype.Service;

import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryRepository;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummarySourceQuery;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryLifecycle.RecipientAssessment;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryVoiceType;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest;
import com.ucware.ai_orchestrator.policy.application.AiExecutionPolicyService;
import com.ucware.ai_orchestrator.policy.domain.AiExecutionPolicyDecision;
import com.ucware.ai_orchestrator.policy.domain.AiExecutionPolicyReason;
import com.ucware.ai_orchestrator.policy.domain.AiFeature;

@Service
public class MessageAudioSummaryTriggerService implements HandleLabelTriggeredAudioSummary {

    private final AudioSummaryRepository repository;
    private final AudioSummarySourceQuery sourceQuery;
    private final AiExecutionPolicyService policyService;

    public MessageAudioSummaryTriggerService(AudioSummaryRepository repository,
            AudioSummarySourceQuery sourceQuery, AiExecutionPolicyService policyService) {
        this.repository = repository;
        this.sourceQuery = sourceQuery;
        this.policyService = policyService;
    }

    @Override
    public AudioSummaryOperationResult handle(LabelTriggeredAudioSummaryRequest request) {
        if (!request.expiresAt().isAfter(repository.currentTime())) {
            return AudioSummaryOperationResult.rejected("TRIGGER_EXPIRED");
        }

        // The source must be confirmed by its owner before creating any lifecycle.
        AudioSummarySourceQuery.SourceAccess source;
        try {
            source = sourceQuery.findMessage(request.tenantId(), request.sourceRef().ref(),
                    request.recipients().stream().map(r -> r.userId()).toList())
                    .orElseThrow(() -> new AudioSummaryRequestException(SOURCE_NOT_FOUND));
        } catch (AudioSummaryRequestException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            throw new AudioSummaryRequestException(SOURCE_UNAVAILABLE, exception);
        }
        if (!request.tenantId().equals(source.tenantId())
                || !request.sourceRef().ref().equals(source.messageRef())) {
            throw new AudioSummaryRequestException(SOURCE_UNAVAILABLE);
        }

        List<RecipientAssessment> assessments = new ArrayList<>();
        List<AudioSummaryVoiceType> requiredTypes = new ArrayList<>();
        for (var recipient : request.recipients()) {
            AiExecutionPolicyDecision policy = evaluatePolicy(request.tenantId(), recipient.userId());
            String reason = !policy.allowed() ? "POLICY_" + policy.reason().name()
                    : !source.sourceRecipientIds().contains(recipient.userId()) ? "PERMISSION_DENIED" : null;
            assessments.add(new RecipientAssessment(recipient.userId(), reason == null, reason));
            if (reason == null) {
                requiredTypes.add(recipient.voiceType());
            }
        }
        if (requiredTypes.isEmpty()) {
            return AudioSummaryOperationResult.rejected("NO_ELIGIBLE_RECIPIENTS");
        }
        // Owner and policy calls may consume the remaining trigger validity.
        if (!request.expiresAt().isAfter(repository.currentTime())) {
            return AudioSummaryOperationResult.rejected("TRIGGER_EXPIRED");
        }
        var creation = repository.create(request, AudioSummaryVoiceType.aggregate(requiredTypes), assessments,
                source.sendId(), source.sendName());
        
        return creation.created() ? AudioSummaryOperationResult.created(creation.lifecycle())
                : AudioSummaryOperationResult.existing(creation.lifecycle());
    }

    private AiExecutionPolicyDecision evaluatePolicy(String tenantId, String userId) {
        AiExecutionPolicyDecision decision;
        try {
            decision = policyService.evaluateFeatureForUser(tenantId, AiFeature.MESSAGE_AUDIO_SUMMARY, userId);
        } catch (RuntimeException exception) {
            throw new AudioSummaryRequestException(POLICY_UNAVAILABLE, exception);
        }
        if (decision == null || decision.reason() == AiExecutionPolicyReason.GLOBAL_POLICY_UNAVAILABLE
                || decision.reason() == AiExecutionPolicyReason.USER_POLICY_UNAVAILABLE) {
            throw new AudioSummaryRequestException(POLICY_UNAVAILABLE);
        }
        return decision;
    }
}
