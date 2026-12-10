package com.ucware.ai_orchestrator.messageaudiosummary.application.port;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryExecutionResult;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryVoiceType;

public interface AudioSummaryExecutionGateway {
    AudioSummaryExecutionResult start(Command command);
    AudioSummaryExecutionResult status(String tenantId, String executionId);

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record Command(String executionId, String tenantId, String taskType, int contractVersion, Input input) {
        public static final String TASK_TYPE = "MESSAGE_AUDIO_SUMMARY";
        public static final int CONTRACT_VERSION = 2;
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record Input(String requestId, String type, Message message, Voice voice, AudioOptions audioOptions) { }

    // Profile/consent integration is deferred; v2 sends only the requested voice type.
    record Voice(AudioSummaryVoiceType type) { }
    record AudioOptions(String language, String format) { }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record Message(String messageRef, String subject, String body, BodyFormat bodyFormat) {
        public Message {
            if (body == null || body.isBlank() || bodyFormat == null) {
                throw new IllegalArgumentException("Message body and format are required");
            }
        }
    }
    enum BodyFormat { HTML, TEXT }
}
