package com.ucware.ai_orchestrator.messageaudiosummary.application.port;

import java.time.Duration;
import java.util.List;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryReadyNotificationGateway.Notification;

public interface AudioSummaryReadyNotificationRepository {
    List<Claim> claim(int limit, Duration lease);
    void accepted(Claim claim);
    void retry(Claim claim, Duration delay);

    record Claim(Notification notification, String token) { }
}
