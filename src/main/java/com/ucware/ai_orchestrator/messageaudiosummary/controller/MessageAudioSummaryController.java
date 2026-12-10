package com.ucware.ai_orchestrator.messageaudiosummary.controller;

import java.time.Instant;
import java.util.List;

import com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryOperationResult;
import com.ucware.ai_orchestrator.messageaudiosummary.application.HandleLabelTriggeredAudioSummary;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryVoiceType;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest.Recipient;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest.SourceRef;

import com.ucware.ai_orchestrator.messageaudiosummary.domain.TestAudioSummarySource;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Null;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/${api.version}/message-audio-summaries")
public class MessageAudioSummaryController {

    private final HandleLabelTriggeredAudioSummary handleLabelTriggeredAudioSummary;

    public MessageAudioSummaryController(HandleLabelTriggeredAudioSummary handleLabelTriggeredAudioSummary) {
        this.handleLabelTriggeredAudioSummary = handleLabelTriggeredAudioSummary;
    }

    @PostMapping("/label-triggered")
    public ResponseEntity<LabelTriggeredGenerationResponse> requestLabelTriggeredGeneration(
            @Valid @RequestBody LabelTriggeredGenerationRequest request) {
        if (TestAudioSummarySource.isTest(request.sourceRef().ref())) {
            throw new IllegalArgumentException("Test messages require the test endpoint");
        }
        AudioSummaryOperationResult result = handleLabelTriggeredAudioSummary.handle(request.toDomain());
        var response = LabelTriggeredGenerationResponse.from(result, request);
        return result.outcome() == AudioSummaryOperationResult.Outcome.CREATED
                ? ResponseEntity.accepted().body(response) : ResponseEntity.ok(response);
    }

    public record LabelTriggeredGenerationRequest(
            @NotBlank String requestId,
            @NotBlank String triggerId,
            @NotBlank String tenantId,
            @NotBlank String triggerType,
            @NotNull @Valid SourceRefRequest sourceRef,
            @NotEmpty List<@NotNull @Valid RecipientRequest> recipients,
            @NotNull Instant occurredAt,
            @NotNull Instant expiresAt,
            @NotNull @Valid AudioOptionsRequest audioOptions,
            @Null String userId,
            @Null Object routingRef) {

        LabelTriggeredAudioSummaryRequest toDomain() {
            return new LabelTriggeredAudioSummaryRequest(requestId, triggerId, tenantId, triggerType,
                    new SourceRef(sourceRef.type(), sourceRef.ref()),
                    recipients.stream().map(r -> new Recipient(r.userId(), AudioSummaryVoiceType.valueOf(r.voiceType()),
                            r.matchedLabelIds(), r.eligibleLabelIds())).toList(),
                    occurredAt, expiresAt, AudioSummaryVoiceType.valueOf(audioOptions.voiceType()));
        }
    }

    public record SourceRefRequest(@NotBlank String type, @NotBlank String ref) {
    }

    public record RecipientRequest(
            @NotBlank String userId,
            @NotBlank String voiceType,
            @NotEmpty List<@NotBlank String> matchedLabelIds,
            @NotEmpty List<@NotBlank String> eligibleLabelIds) {
    }

    public record AudioOptionsRequest(@NotBlank String voiceType) {
    }

    public record LabelTriggeredGenerationResponse(
            String requestId,
            String triggerId,
            AudioSummaryOperationResult.Outcome outcome,
            String reason,
            String status,
            AudioSummaryVoiceType requiredVoiceType,
            long eligibleRecipientCount) {

        static LabelTriggeredGenerationResponse from(AudioSummaryOperationResult result,
                LabelTriggeredGenerationRequest request) {
            var lifecycle = result.lifecycle();
            return new LabelTriggeredGenerationResponse(
                    lifecycle == null ? request.requestId() : lifecycle.request().requestId(),
                    lifecycle == null ? request.triggerId() : lifecycle.request().triggerId(),
                    result.outcome(), result.reason(), lifecycle == null ? null : lifecycle.status().name(),
                    lifecycle == null ? null : lifecycle.requiredVoiceType(),
                    lifecycle == null ? 0 : lifecycle.recipients().stream().filter(r -> r.eligible()).count());
        }
    }
}
