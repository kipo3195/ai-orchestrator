package com.ucware.ai_orchestrator.messageaudiosummary.application;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryExecutionGateway.Message;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryExecutionGateway.BodyFormat;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.TestAudioSummaryMessageRepository;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.TestAudioSummaryMessageRepository.StoredMessage;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest.SourceRef;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.TestAudioSummarySource;

@Service
@ConditionalOnProperty(prefix = "message-audio-summary.test-api", name = "enabled", havingValue = "true")
public class TestMessageAudioSummaryService {
    private final TestAudioSummaryMessageRepository messages;
    private final HandleLabelTriggeredAudioSummary handler;
    private final byte[] apiKey;

    public TestMessageAudioSummaryService(TestAudioSummaryMessageRepository messages,
            HandleLabelTriggeredAudioSummary handler,
            @Value("${message-audio-summary.test-api.api-key:}") String apiKey) {
        if (apiKey.isBlank()) {
            throw new IllegalArgumentException("Test API requires a non-empty API key");
        }
        this.messages = messages;
        this.handler = handler;
        this.apiKey = apiKey.getBytes(StandardCharsets.UTF_8);
    }

    public void authorize(String suppliedKey) {
        if (suppliedKey == null || !MessageDigest.isEqual(apiKey, suppliedKey.getBytes(StandardCharsets.UTF_8))) {
            throw new TestApiAccessDeniedException();
        }
    }

    @Transactional
    public Submission submit(LabelTriggeredAudioSummaryRequest supplied, String subject, String body, BodyFormat format) {
        String ref = TestAudioSummarySource.reference(supplied.tenantId(), supplied.sourceRef().ref());
        SourceRef source = new SourceRef("MESSAGE", ref);
        var request = new LabelTriggeredAudioSummaryRequest(supplied.requestId(), supplied.triggerId(),
                supplied.tenantId(), supplied.triggerType(), source, supplied.recipients(),
                supplied.occurredAt(), supplied.expiresAt(), supplied.requestedVoiceType());
        Set<String> recipients = supplied.recipients().stream().map(r -> r.userId()).collect(Collectors.toSet());
        messages.save(supplied.tenantId(), new StoredMessage(new Message(ref, subject, body, format), recipients));
        return new Submission(handler.handle(request), source);
    }

    public record Submission(AudioSummaryOperationResult result, SourceRef sourceRef) { }

    public static class TestApiAccessDeniedException extends RuntimeException { }
}
