package com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.config;

import static org.assertj.core.api.Assertions.*;

import org.junit.jupiter.api.Test;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ucware.ai_orchestrator.global.infrastructure.http.ServiceApiKeyProperties;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryExecutionGateway;
import com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.client.OmniAiAudioSummaryClient;

class AudioSummaryExecutionConfigurationTests {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(Config.class, OmniAiAudioSummaryClient.class, AudioSummaryExecutionConfiguration.class);

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties({AudioSummaryAiProperties.class, ServiceApiKeyProperties.class})
    static class Config {
        @Bean ObjectMapper objectMapper() { return new ObjectMapper().findAndRegisterModules(); }
    }

    @Test
    void enabledUsesOneRealClientAndSeparateDefaultScheduler() {
        runner.withPropertyValues("omni-ai.message-audio-summary.enabled=true",
                "omni-ai.message-audio-summary.base-url=http://127.0.0.1:9").run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(AudioSummaryExecutionGateway.class);
            assertThat(context.getBean(AudioSummaryExecutionGateway.class)).isInstanceOf(OmniAiAudioSummaryClient.class);
            assertThat(context.getBean("taskScheduler")).isNotSameAs(context.getBean("audioSummaryTaskScheduler"));
        });
    }

    @Test
    void disabledLeavesOnlyUnavailableGateway() {
        runner.run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(AudioSummaryExecutionGateway.class);
            assertThatThrownBy(() -> context.getBean(AudioSummaryExecutionGateway.class).status("tenant", "execution"))
                    .isInstanceOf(IllegalStateException.class);
        });
    }

    @Test
    void executorRejectsSaturationWithoutExecutingOnCommittingThread() {
        runner.withPropertyValues("omni-ai.message-audio-summary.execution-pool-size=1",
                "omni-ai.message-audio-summary.queue-capacity=0").run(context -> {
            var executor = context.getBean("audioSummaryExecutor", java.util.concurrent.Executor.class);
            var started = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            try {
                executor.execute(() -> {
                    started.countDown();
                    try { release.await(5, TimeUnit.SECONDS); }
                    catch (InterruptedException exception) { Thread.currentThread().interrupt(); }
                });
                assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> executor.execute(() -> fail("Must not execute on the caller thread")))
                        .isInstanceOf(RejectedExecutionException.class);
            } finally { release.countDown(); }
        });
    }
}
