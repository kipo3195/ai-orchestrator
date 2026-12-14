package com.ucware.ai_orchestrator.messageaudiosummary.application.port;

import java.time.Instant;
import java.util.List;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryVoiceType;

public interface AudioSummaryReadyNotificationGateway {
    void notifyReady(Notification notification);

    record Notification(String tenantId, List<String> userIds, AudioSummaryVoiceType voiceType, String deliveryId, String messageRef,
            String audioRef, Instant expiresAt, String sendId, String sendName, String lifecycleId,
            String eventId, long revision, String state, Instant occurredAt) {
        public Notification {
            userIds = List.copyOf(userIds);
            if (userIds.isEmpty() || (voiceType != AudioSummaryVoiceType.D && voiceType != AudioSummaryVoiceType.S)) {
                throw new IllegalArgumentException("Ready notification requires recipients and a D/S voice type");
            }
        }
    }
}
