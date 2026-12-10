package com.ucware.ai_orchestrator.messageaudiosummary.application.port;

import java.util.Optional;
import java.util.Set;

public interface TestAudioSummaryMessageRepository {
    void save(String tenantId, StoredMessage message);
    Optional<StoredMessage> find(String tenantId, String messageRef);

    record StoredMessage(AudioSummaryExecutionGateway.Message message, Set<String> recipientIds) {
        public StoredMessage {
            recipientIds = Set.copyOf(recipientIds);
        }
    }
}
