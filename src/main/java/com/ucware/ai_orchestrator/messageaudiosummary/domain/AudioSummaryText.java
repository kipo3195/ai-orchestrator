package com.ucware.ai_orchestrator.messageaudiosummary.domain;

import java.time.Instant;

/** A summary shared by all voice types for the same source and summary specification. */
public record AudioSummaryText(
        String summaryId,
        String specificationVersion,
        int attempt,
        Status status,
        String omniExecutionId,
        String text,
        Instant validUntil) {

    public static final String SPECIFICATION_VERSION = "v1";

    public enum Status { QUEUED, RUNNING, COMPLETED, FAILED }

    public boolean reusableAt(Instant now) {
        return status == Status.COMPLETED && text != null && !text.isBlank()
                && validUntil != null && validUntil.isAfter(now);
    }

    public boolean inProgress() {
        return status == Status.QUEUED || status == Status.RUNNING;
    }
}
