package com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.client;

import java.util.List;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryRequestException;
import com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryRequestException.Reason;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryExecutionGateway.Message;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummarySourceQuery;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.TestAudioSummaryMessageRepository;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.TestAudioSummarySource;

@Component
@Primary
@ConditionalOnProperty(prefix = "message-audio-summary.test-api", name = "enabled", havingValue = "true")
public class TestMessageAudioSummarySourceRouter implements AudioSummarySourceQuery {
    private final AudioSummarySourceQuery owner;
    private final TestAudioSummaryMessageRepository messages;

    public TestMessageAudioSummarySourceRouter(
            @Qualifier("messageOwnerAudioSummarySourceQuery") AudioSummarySourceQuery owner,
            TestAudioSummaryMessageRepository messages) {
        this.owner = owner;
        this.messages = messages;
    }

    @Override
    public Optional<SourceAccess> findMessage(String tenantId, String ref, List<String> recipientIds) {
        if (!TestAudioSummarySource.isTest(ref)) {
            return owner.findMessage(tenantId, ref, recipientIds);
        }
        return messages.find(tenantId, ref).map(stored -> new SourceAccess(tenantId, ref, stored.recipientIds()));
    }

    @Override
    public Message findContent(String tenantId, String ref, List<String> recipientIds) {
        if (!TestAudioSummarySource.isTest(ref)) {
            return owner.findContent(tenantId, ref, recipientIds);
        }
        var stored = messages.find(tenantId, ref)
                .orElseThrow(() -> new AudioSummaryRequestException(Reason.SOURCE_NOT_FOUND));
        if (!stored.recipientIds().containsAll(recipientIds)) {
            throw new AudioSummaryRequestException(Reason.SOURCE_UNAVAILABLE);
        }
        return stored.message();
    }
}
