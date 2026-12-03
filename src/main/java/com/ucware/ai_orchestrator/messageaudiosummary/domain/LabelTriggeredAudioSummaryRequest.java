package com.ucware.ai_orchestrator.messageaudiosummary.domain;

import java.time.Instant;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

public record LabelTriggeredAudioSummaryRequest(
        String requestId,
        String triggerId,
        String tenantId,
        String triggerType,
        SourceRef sourceRef,
        List<Recipient> recipients,
        Instant occurredAt,
        Instant expiresAt,
        AudioSummaryVoiceType requestedVoiceType) {

    public LabelTriggeredAudioSummaryRequest {
        requireIdentifier(requestId, "requestId", 100);
        requireIdentifier(triggerId, "triggerId", 100);
        requireIdentifier(tenantId, "tenantId", 100);
        if (!"LABEL_MATCHED".equals(triggerType)) {
            throw new IllegalArgumentException("Only LABEL_MATCHED is supported");
        }
        requireValue(sourceRef, "sourceRef");
        requireValue(recipients, "recipients");
        requireValue(occurredAt, "occurredAt");
        requireValue(expiresAt, "expiresAt");
        requireValue(requestedVoiceType, "requestedVoiceType");
        if (!expiresAt.isAfter(occurredAt) || recipients.isEmpty()
                || recipients.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("Invalid trigger time or recipients");
        }
        if (new HashSet<>(recipients.stream().map(Recipient::userId).toList()).size() != recipients.size()) {
            throw new IllegalArgumentException("Duplicate recipient");
        }
        recipients = recipients.stream().sorted(Comparator.comparing(Recipient::userId)).toList();
        if (AudioSummaryVoiceType.aggregate(recipients.stream().map(Recipient::voiceType).toList())
                != requestedVoiceType) {
            throw new IllegalArgumentException("Aggregated voice type does not match recipients");
        }
    }

    public boolean sameSourceSnapshot(LabelTriggeredAudioSummaryRequest other) {
        return tenantId.equals(other.tenantId) && triggerType.equals(other.triggerType)
                && sourceRef.equals(other.sourceRef) && recipients.equals(other.recipients)
                && requestedVoiceType == other.requestedVoiceType;
    }

    public record SourceRef(String type, String ref) {
        public SourceRef {
            if (!"MESSAGE".equals(type)) {
                throw new IllegalArgumentException("Only MESSAGE is supported");
            }
            requireIdentifier(ref, "sourceRef.ref", 200);
        }
    }

    public record Recipient(String userId, AudioSummaryVoiceType voiceType,
            List<String> matchedLabelIds, List<String> eligibleLabelIds) {
        public Recipient {
            requireIdentifier(userId, "userId", 100);
            if (voiceType != AudioSummaryVoiceType.D && voiceType != AudioSummaryVoiceType.S) {
                throw new IllegalArgumentException("Recipient voice type must be D or S");
            }
            matchedLabelIds = normalizedLabels(matchedLabelIds);
            eligibleLabelIds = normalizedLabels(eligibleLabelIds);
            if (eligibleLabelIds.isEmpty() || !matchedLabelIds.containsAll(eligibleLabelIds)) {
                throw new IllegalArgumentException("Eligible labels must be a non-empty subset of matched labels");
            }
        }
    }

    private static List<String> normalizedLabels(List<String> labels) {
        requireValue(labels, "labels");
        labels.forEach(label -> requireIdentifier(label, "labelId", 100));
        return labels.stream().distinct().sorted().toList();
    }

    private static void requireIdentifier(String value, String name, int maxLength) {
        if (value == null || value.isBlank() || !value.equals(value.strip()) || value.length() > maxLength
                || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Invalid " + name);
        }
    }

    private static void requireValue(Object value, String name) {
        if (value == null) {
            throw new IllegalArgumentException(name + " is required");
        }
    }
}
