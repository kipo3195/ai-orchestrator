package com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryRequestException;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummarySourceQuery;
import com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.client.TestMessageAudioSummarySourceRouter;

@Configuration
public class AudioSummaryPortsConfiguration {

    private static final Logger logger = LoggerFactory.getLogger(AudioSummaryPortsConfiguration.class);

    @Bean("messageOwnerAudioSummarySourceQuery")
    @ConditionalOnMissingBean(value = AudioSummarySourceQuery.class,
            ignored = TestMessageAudioSummarySourceRouter.class)
    AudioSummarySourceQuery unavailableAudioSummarySourceQuery() {
        return (tenantId, messageRef, recipients) -> {
            logger.warn("his_note MSG_INFO unavailable. messageRef={}, reason=MESSAGE_OWNER_NOT_CONFIGURED", messageRef);
            throw new AudioSummaryRequestException(AudioSummaryRequestException.Reason.SOURCE_UNAVAILABLE);
        };
    }
}
