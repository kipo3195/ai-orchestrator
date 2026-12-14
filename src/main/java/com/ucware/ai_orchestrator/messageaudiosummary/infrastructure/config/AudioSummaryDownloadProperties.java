package com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.config;

import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("omni-ai.message-audio-summary.download")
public record AudioSummaryDownloadProperties(URI baseUrl, String path, Duration connectTimeout,
        Duration readTimeout, Duration streamTimeout, int poolSize) {
    public AudioSummaryDownloadProperties {
        path = path == null ? "/ai/v1/message-audio-summary/audio/{audioRef}/chunks/{chunkIndex}" : path;
        connectTimeout = connectTimeout == null ? Duration.ofSeconds(3) : connectTimeout;
        readTimeout = readTimeout == null ? Duration.ofSeconds(5) : readTimeout;
        streamTimeout = streamTimeout == null ? Duration.ofMinutes(2) : streamTimeout;
        poolSize = poolSize == 0 ? 4 : poolSize;
        if (!path.startsWith("/") || path.startsWith("//")
                || !(path.contains("{chunkRef}") || (path.contains("{audioRef}") && path.contains("{chunkIndex}")))
                || invalid(connectTimeout) || invalid(readTimeout) || invalid(streamTimeout) || poolSize < 1) {
            throw new IllegalArgumentException("Invalid audio download configuration");
        }
        if (baseUrl != null && !("http".equals(baseUrl.getScheme()) || "https".equals(baseUrl.getScheme()))) {
            throw new IllegalArgumentException("Audio download base URL must use HTTP or HTTPS");
        }
    }
    private static boolean invalid(Duration duration) {
        return duration.isNegative() || duration.toMillis() < 1 || duration.toMillis() > Integer.MAX_VALUE;
    }
}
