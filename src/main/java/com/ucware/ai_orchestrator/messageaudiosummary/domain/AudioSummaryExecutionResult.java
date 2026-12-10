package com.ucware.ai_orchestrator.messageaudiosummary.domain;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;

/** Status snapshots and incremental callbacks use the same idempotent merge contract. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AudioSummaryExecutionResult(String executionId, String taskType, int contractVersion,
        Status status, Result result, String failureReason) {
    public enum Status { ACCEPTED, RUNNING, SUCCEEDED, FAILED, CANCELLED, UNKNOWN, NOT_FOUND }
    public record Result(String messageRef, List<UiPart> uiParts, List<Audio> audio) {
        public Result {
            uiParts = uiParts == null ? List.of() : List.copyOf(uiParts);
            audio = audio == null ? List.of() : List.copyOf(audio);
        }
    }
    public record UiPart(@JsonProperty(required = true) @JsonSetter(nulls = Nulls.FAIL) int chunkIndex, String uiText) { }
    public record Chunk(@JsonProperty(required = true) @JsonSetter(nulls = Nulls.FAIL) int chunkIndex,
            String chunkRef, String format,
            @JsonProperty(required = true) @JsonSetter(nulls = Nulls.FAIL) long durationMs,
            @JsonProperty(required = true) @JsonSetter(nulls = Nulls.FAIL) long sizeBytes, Instant expiresAt) {
        public Chunk {
            // Both supported databases store microsecond timestamps; normalize before immutable comparisons.
            if (expiresAt != null) { expiresAt = expiresAt.truncatedTo(java.time.temporal.ChronoUnit.MICROS); }
        }
    }
    public record Audio(AudioSummaryVoiceType requestedVoiceType, AudioSummaryVoiceType voiceType,
            String audioRef, Status status, List<Chunk> chunks, String voiceProfileVersion, String failureReason) {
        public Audio { chunks = chunks == null ? List.of() : List.copyOf(chunks); }
    }

    public void validate() {
        if (blank(executionId) || !"MESSAGE_AUDIO_SUMMARY".equals(taskType) || contractVersion != 2
                || (failureReason != null && failureReason.length() > 200)
                || status == null || (status == Status.SUCCEEDED && result == null)
                || (status == Status.FAILED && blank(failureReason))
                || ((status == Status.ACCEPTED || status == Status.UNKNOWN || status == Status.NOT_FOUND) && result != null)) {
            throw new IllegalArgumentException("Invalid audio summary execution result");
        }
        if (result == null) { return; }
        if (blank(result.messageRef())) { throw new IllegalArgumentException("Missing message reference"); }
        var indexes = new HashSet<Integer>();
        for (var part : result.uiParts()) {
            if (part.chunkIndex() < 0 || blank(part.uiText()) || !indexes.add(part.chunkIndex())) {
                throw new IllegalArgumentException("Invalid UI part");
            }
        }
        // uiParts is a full immutable script snapshot, while audio chunks can be incremental.
        for (int i = 0; i < result.uiParts().size(); i++) {
            if (!indexes.contains(i)) { throw new IllegalArgumentException("Non-contiguous UI script"); }
        }
        var types = new HashSet<AudioSummaryVoiceType>();
        for (var audio : result.audio()) {
            if (!individual(audio.requestedVoiceType()) || !individual(audio.voiceType())
                    || !types.add(audio.requestedVoiceType()) || blank(audio.audioRef())
                    || audio.audioRef().length() > 200 || audio.status() == null
                    || (audio.voiceProfileVersion() != null && audio.voiceProfileVersion().length() > 200)
                    || (audio.failureReason() != null && audio.failureReason().length() > 200)
                    || !(audio.status() == Status.RUNNING || terminal(audio.status()))
                    || (audio.status() == Status.FAILED && blank(audio.failureReason()))) {
                throw new IllegalArgumentException("Invalid voice result");
            }
            indexes.clear();
            for (var chunk : audio.chunks()) {
                if (chunk.chunkIndex() < 0 || !indexes.add(chunk.chunkIndex()) || blank(chunk.chunkRef())
                        || chunk.chunkRef().length() > 1000 || blank(chunk.format()) || chunk.format().length() > 40
                        || chunk.durationMs() < 0 || chunk.sizeBytes() <= 0 || chunk.expiresAt() == null) {
                    throw new IllegalArgumentException("Invalid audio chunk");
                }
            }
        }
    }
    public static boolean terminal(Status status) {
        return status == Status.SUCCEEDED || status == Status.FAILED || status == Status.CANCELLED;
    }
    private static boolean individual(AudioSummaryVoiceType type) {
        return type == AudioSummaryVoiceType.D || type == AudioSummaryVoiceType.S;
    }
    private static boolean blank(String value) { return value == null || value.isBlank(); }
}
