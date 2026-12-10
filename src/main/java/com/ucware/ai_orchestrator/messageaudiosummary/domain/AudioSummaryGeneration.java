package com.ucware.ai_orchestrator.messageaudiosummary.domain;

import java.time.Instant;

public record AudioSummaryGeneration(
        String generationId,
        AudioSummaryVoiceType voiceType,
        String specificationVersion,
        int attempt,
        Status status,
        FileStatus fileStatus,
        Availability availability,
        String omniExecutionId,
        String fileRef,
        Instant validUntil,
        String audioRef,
        boolean generationFinished,
        boolean resultSynchronized) {

    // Bump when the generation specification changes. A means D + S, never an artifact type.
    public static final String SPECIFICATION_VERSION = "v2";

    public AudioSummaryGeneration(String generationId, AudioSummaryVoiceType voiceType, String specificationVersion,
            int attempt, Status status, FileStatus fileStatus, Availability availability, String omniExecutionId,
            String fileRef, Instant validUntil) {
        this(generationId, voiceType, specificationVersion, attempt, status, fileStatus, availability,
                omniExecutionId, fileRef, validUntil, null, false, false);
    }

    public enum Status { QUEUED, RUNNING, COMPLETED, FAILED }

    public enum FileStatus { PENDING, CONVERTING, STORED, FAILED }

    // Availability describes prepared audio, independently of execution progress and user authorization.
    public enum Availability { NOT_READY, PARTIALLY_AVAILABLE, AVAILABLE, UNAVAILABLE }

    public boolean reusableAt(Instant now) {
        return availability == Availability.AVAILABLE
                && status == Status.COMPLETED && fileStatus == FileStatus.STORED
                && audioRef != null && !audioRef.isBlank() && generationFinished && resultSynchronized
                && validUntil != null && validUntil.isAfter(now);
    }

    public boolean inProgress() {
        return (status == Status.QUEUED || status == Status.RUNNING) && fileStatus != FileStatus.FAILED;
    }
}
