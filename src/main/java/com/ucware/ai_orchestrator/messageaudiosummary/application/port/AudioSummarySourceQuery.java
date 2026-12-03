package com.ucware.ai_orchestrator.messageaudiosummary.application.port;

import java.util.List;
import java.util.Optional;
import java.util.Set;

public interface AudioSummarySourceQuery {

    // Empty only when the owner confirms that the source does not exist.
    Optional<SourceAccess> findMessage(String tenantId, String messageRef, List<String> recipientIds);

    record SourceAccess(String tenantId, String messageRef, Set<String> sourceRecipientIds) {
        public SourceAccess {
            sourceRecipientIds = Set.copyOf(sourceRecipientIds);
        }
    }
}
