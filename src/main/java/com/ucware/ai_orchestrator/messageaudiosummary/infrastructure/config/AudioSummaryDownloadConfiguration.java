package com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

@Configuration(proxyBeanMethods = false)
public class AudioSummaryDownloadConfiguration {
    @Bean
    ThreadPoolTaskExecutor audioSummaryDownloadExecutor(AudioSummaryDownloadProperties properties) {
        var executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(properties.poolSize());
        executor.setMaxPoolSize(properties.poolSize());
        executor.setQueueCapacity(0);
        executor.setThreadNamePrefix("audio-summary-download-");
        return executor;
    }
}
