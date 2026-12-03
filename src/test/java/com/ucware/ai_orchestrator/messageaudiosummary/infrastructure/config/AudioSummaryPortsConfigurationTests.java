package com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.config;

import static org.assertj.core.api.Assertions.*;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ucware.ai_orchestrator.global.infrastructure.http.ServiceApiKeyProperties;
import com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryRequestException;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummarySourceQuery;
import com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.client.WebSocketServiceAudioSummarySourceQuery;

class AudioSummaryPortsConfigurationTests {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(Config.class, WebSocketServiceAudioSummarySourceQuery.class,
                    AudioSummaryPortsConfiguration.class);

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties({AudioSummaryQueryProperties.class, ServiceApiKeyProperties.class})
    static class Config {
        @Bean ObjectMapper objectMapper() { return new ObjectMapper(); }
    }

    @Test
    void unconfiguredOwnerFailsClosedInsteadOfAcceptingOrReportingSourceMissing() {
        runner.run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(AudioSummarySourceQuery.class);
            assertThatThrownBy(() -> context.getBean(AudioSummarySourceQuery.class)
                    .findMessage("ucware", "message-1", List.of("user-1")))
                    .isInstanceOfSatisfying(AudioSummaryRequestException.class,
                            ex -> assertThat(ex.reason()).isEqualTo(AudioSummaryRequestException.Reason.SOURCE_UNAVAILABLE));
        });
    }

    @Test
    void configuredOwnerUsesRealAdapterAndNoFallbackBean() {
        runner.withPropertyValues("message-audio-summary.message-query.base-url=http://127.0.0.1:9",
                "message-audio-summary.message-query.tenant-id=ucware").run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(AudioSummarySourceQuery.class);
            assertThat(context.getBean(AudioSummarySourceQuery.class)).isInstanceOf(WebSocketServiceAudioSummarySourceQuery.class);
        });
    }

    @Test
    void configuredOwnerRequiresExplicitTenantBinding() {
        runner.withPropertyValues("message-audio-summary.message-query.base-url=http://127.0.0.1:9")
                .run(context -> assertThat(context).hasFailed());
    }
}
