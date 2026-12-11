package com.ucware.ai_orchestrator.messageaudiosummary.application.port;

import java.time.Instant;

public interface AudioSummaryReadyNotificationGateway {
    void notifyReady(Notification notification);

    record Notification(String tenantId, String userId, String deliveryId, String messageRef,
            String audioRef, Instant expiresAt, String sendId, String sendName, String lifecycleId,
            String eventId, long revision, String state, Instant occurredAt) {
    }
}
