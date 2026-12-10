package com.ucware.ai_orchestrator.messageaudiosummary.controller;

import java.time.Instant;
import java.util.List;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Null;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryOperationResult;
import com.ucware.ai_orchestrator.messageaudiosummary.application.TestMessageAudioSummaryService;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryExecutionGateway.BodyFormat;
import com.ucware.ai_orchestrator.messageaudiosummary.controller.MessageAudioSummaryController.*;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryVoiceType;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest.SourceRef;

@RestController
@RequestMapping("/api/${api.version}/test/message-audio-summaries")
@ConditionalOnProperty(prefix = "message-audio-summary.test-api", name = "enabled", havingValue = "true")
public class TestMessageAudioSummaryController {
    private final TestMessageAudioSummaryService service;

    public TestMessageAudioSummaryController(TestMessageAudioSummaryService service) {
        this.service = service;
    }

    @PostMapping("/label-triggered")
    public ResponseEntity<TestGenerationResponse> submit(
            @RequestHeader(value = "X-Test-Api-Key", required = false) String key,
            @Valid @RequestBody TestGenerationRequest request) {
        service.authorize(key);
        var trigger = request.trigger();
        var submission = service.submit(trigger.toDomain(), request.message().subject(),
                request.message().body(), request.message().bodyFormat());
        var response = LabelTriggeredGenerationResponse.from(submission.result(), trigger);
        var body = new TestGenerationResponse(response.requestId(), response.triggerId(), response.outcome(),
                response.reason(), response.status(), response.requiredVoiceType(), response.eligibleRecipientCount(),
                submission.sourceRef());
        return submission.result().outcome() == AudioSummaryOperationResult.Outcome.CREATED
                ? ResponseEntity.accepted().body(body) : ResponseEntity.ok(body);
    }

    public record TestGenerationRequest(
            @NotBlank String requestId, @NotBlank String triggerId, @NotBlank String tenantId,
            @NotBlank String triggerType, @NotNull @Valid SourceRefRequest sourceRef,
            @NotEmpty List<@NotNull @Valid RecipientRequest> recipients,
            @NotNull Instant occurredAt, @NotNull Instant expiresAt,
            @NotNull @Valid AudioOptionsRequest audioOptions,
            @Null String userId, @Null Object routingRef,
            @NotNull @Valid MessageRequest message) {
        LabelTriggeredGenerationRequest trigger() {
            return new LabelTriggeredGenerationRequest(requestId, triggerId, tenantId, triggerType, sourceRef,
                    recipients, occurredAt, expiresAt, audioOptions, userId, routingRef);
        }
    }

    public record MessageRequest(String subject, @NotBlank String body, @NotNull BodyFormat bodyFormat) { }

    public record TestGenerationResponse(String requestId, String triggerId,
            AudioSummaryOperationResult.Outcome outcome, String reason, String status,
            AudioSummaryVoiceType requiredVoiceType, long eligibleRecipientCount, SourceRef sourceRef) { }
}
