package com.ucware.ai_orchestrator.messageaudiosummary.application.port;

import java.util.List;
import java.util.Optional;
import java.util.Set;

public interface AudioSummarySourceQuery {

    // Empty only when the owner confirms that the source does not exist.
    Optional<SourceAccess> findMessage(String tenantId, String messageRef, List<String> recipientIds);

    default AudioSummaryExecutionGateway.Message findContent(String tenantId, String messageRef,
            List<String> recipientIds) {
        throw new UnsupportedOperationException("Message content lookup is not configured");
    }

    record SourceAccess(String tenantId, String messageRef, Set<String> sourceRecipientIds,
            String sendId, String sendName) {
        public SourceAccess(String tenantId, String messageRef, Set<String> sourceRecipientIds) {
            this(tenantId, messageRef, sourceRecipientIds, null, null);
        }

        public SourceAccess {
            sourceRecipientIds = Set.copyOf(sourceRecipientIds);
        }
    }
}
