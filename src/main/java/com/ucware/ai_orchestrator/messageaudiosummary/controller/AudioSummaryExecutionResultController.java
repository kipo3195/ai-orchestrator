package com.ucware.ai_orchestrator.messageaudiosummary.controller;

import com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryExecutionService;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryExecutionResult;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryExecutionResult.Result;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryExecutionResult.Status;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/${api.version}/message-audio-summaries")
public class AudioSummaryExecutionResultController {
    private final AudioSummaryExecutionService service;
    public AudioSummaryExecutionResultController(AudioSummaryExecutionService service) { this.service = service; }

    @PostMapping("/execution-results")
    public Acknowledgement receive(@RequestHeader("X-Tenant-Id") String tenantId, @Valid @RequestBody Callback request) {
        if (!tenantId.equals(request.tenantId())) { throw new IllegalArgumentException("Callback tenant mismatch"); }
        return new Acknowledgement(service.receive(tenantId, request.toResult()));
    }
    public enum EventType { SCRIPT_READY, PART_READY, COMPLETED, FAILED, CANCELLED }
    public record Callback(@NotBlank String eventId, @NotBlank String tenantId, @NotNull EventType eventType,
            @NotBlank String executionId, @NotBlank String taskType, int contractVersion, @NotNull Status status,
            Result result, String failureReason) {
        AudioSummaryExecutionResult toResult() {
            var value = new AudioSummaryExecutionResult(executionId, taskType, contractVersion, status, result, failureReason);
            value.validate();
            boolean valid = switch (eventType) {
                case SCRIPT_READY -> status == Status.RUNNING && result != null && !result.uiParts().isEmpty();
                case PART_READY -> status == Status.RUNNING && result != null && result.audio().stream().anyMatch(a -> !a.chunks().isEmpty());
                case COMPLETED -> status == Status.SUCCEEDED;
                case FAILED -> status == Status.FAILED;
                case CANCELLED -> status == Status.CANCELLED;
            };
            if (!valid) { throw new IllegalArgumentException("Callback event and status mismatch"); }
            return value;
        }
    }
    public record Acknowledgement(boolean applied) { }
}
