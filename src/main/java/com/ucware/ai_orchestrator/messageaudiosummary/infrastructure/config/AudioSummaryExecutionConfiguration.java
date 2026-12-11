package com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryExecutionGateway;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryExecutionResult;

@Configuration(proxyBeanMethods = false)
public class AudioSummaryExecutionConfiguration {
    @Bean
    ThreadPoolTaskExecutor audioSummaryExecutor(
            @Value("${omni-ai.message-audio-summary.execution-pool-size:4}") int poolSize,
            @Value("${omni-ai.message-audio-summary.queue-capacity:100}") int queueCapacity) {
        if (poolSize < 1 || queueCapacity < 0) {
            throw new IllegalArgumentException("Invalid audio summary executor capacity");
        }
        var executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(poolSize);
        executor.setMaxPoolSize(poolSize);
        executor.setQueueCapacity(queueCapacity);
        executor.setThreadNamePrefix("audio-summary-execution-");
        // Keep rejection explicit: never perform HTTP on the committing request thread.
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(10);
        return executor;
    }

    // Keep unqualified policy/maintenance jobs on the default scheduler, outside blocking Omni calls.
    @Bean
    @ConditionalOnMissingBean(name = "taskScheduler")
    ThreadPoolTaskScheduler taskScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("scheduling-");
        return scheduler;
    }

    @Bean
    ThreadPoolTaskScheduler audioSummaryTaskScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("audio-summary-");
        return scheduler;
    }

    @Bean
    ThreadPoolTaskScheduler audioSummaryNotificationTaskScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("audio-summary-notification-");
        return scheduler;
    }

    @Bean
    @ConditionalOnMissingBean(AudioSummaryExecutionGateway.class)
    AudioSummaryExecutionGateway unavailableAudioSummaryExecutionGateway() {
        return new AudioSummaryExecutionGateway() {
            @Override public AudioSummaryExecutionResult start(Command command) {
                throw new IllegalStateException("Omni audio summary is disabled");
            }
            @Override public AudioSummaryExecutionResult status(String tenantId, String executionId) {
                throw new IllegalStateException("Omni audio summary is disabled");
            }
        };
    }
}
