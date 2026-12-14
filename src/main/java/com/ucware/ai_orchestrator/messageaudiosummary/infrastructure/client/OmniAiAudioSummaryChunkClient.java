package com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.client;

import java.io.FilterInputStream;
import java.io.InputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import com.ucware.ai_orchestrator.global.infrastructure.http.ServiceApiKeyProperties;
import com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryDownloadException;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryChunkGateway;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryExecutionResult.Chunk;
import com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.config.AudioSummaryAiProperties;
import com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.config.AudioSummaryDownloadProperties;
import static com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryDownloadException.Code.AUDIO_STREAM_FAILED;

@Component
public class OmniAiAudioSummaryChunkClient implements AudioSummaryChunkGateway {
    private static final Logger logger = LoggerFactory.getLogger(OmniAiAudioSummaryChunkClient.class);
    private final AudioSummaryDownloadProperties properties;
    private final AudioSummaryAiProperties ai;
    private final ServiceApiKeyProperties.ApiKey apiKey;
    public OmniAiAudioSummaryChunkClient(AudioSummaryDownloadProperties properties, AudioSummaryAiProperties ai,
            ServiceApiKeyProperties keys) { this.properties = properties; this.ai = ai; this.apiKey = keys.ai(); }

    @Override
    public InputStream open(String tenantId, String audioRef, Chunk chunk) {
        long startedAt = System.nanoTime();
        HttpURLConnection connection = null;
        try {
            URI base = properties.baseUrl() == null ? ai.baseUrl() : properties.baseUrl();
            if (base == null) { throw new AudioSummaryDownloadException(AUDIO_STREAM_FAILED); }
            String path = properties.path().replace("{audioRef}", encode(audioRef))
                    .replace("{chunkIndex}", Integer.toString(chunk.chunkIndex()))
                    .replace("{chunkRef}", encode(chunk.chunkRef()));
            connection = (HttpURLConnection) URI.create(base.toString().replaceAll("/+$", "") + path).toURL().openConnection();
            connection.setRequestMethod("GET");
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout((int) properties.connectTimeout().toMillis());
            connection.setReadTimeout((int) properties.readTimeout().toMillis());
            connection.setRequestProperty("X-Tenant-Id", tenantId);
            connection.setRequestProperty("Accept", "application/octet-stream, audio/*");
            connection.setRequestProperty("Accept-Encoding", "identity");
            if (!apiKey.value().isBlank()) { connection.setRequestProperty(apiKey.headerName(), apiKey.value()); }
            logger.info("Omni audio chunk request. method=GET, tenantId={}, audioRef={}, chunkIndex={}, expectedSizeBytes={}",
                    tenantId, audioRef, chunk.chunkIndex(), chunk.sizeBytes());
            int status = connection.getResponseCode();
            long length = connection.getContentLengthLong();
            logger.info("Omni audio chunk response. tenantId={}, audioRef={}, chunkIndex={}, httpStatus={}, contentLength={}, elapsedMs={}",
                    tenantId, audioRef, chunk.chunkIndex(), status, length,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt));
            if (status != 200) { throw new AudioSummaryDownloadException(AUDIO_STREAM_FAILED); }
            if (length >= 0 && length != chunk.sizeBytes()) { throw new AudioSummaryDownloadException(AUDIO_STREAM_FAILED); }
            String type = connection.getContentType();
            String mediaType = type == null ? "" : type.split(";", 2)[0].trim().toLowerCase(java.util.Locale.ROOT);
            if (!(mediaType.startsWith("audio/") || mediaType.equals("application/octet-stream"))) {
                throw new AudioSummaryDownloadException(AUDIO_STREAM_FAILED);
            }
            var opened = connection;
            var input = connection.getInputStream();
            logger.info("Omni audio chunk stream opened. tenantId={}, audioRef={}, chunkIndex={}, mediaType={}",
                    tenantId, audioRef, chunk.chunkIndex(), mediaType);
            return new FilterInputStream(input) {
                @Override public void close() throws IOException {
                    try { super.close(); } finally { opened.disconnect(); }
                }
            };
        } catch (IOException | RuntimeException exception) {
            if (connection != null) { connection.disconnect(); }
            logger.warn("Omni audio chunk request failed. tenantId={}, audioRef={}, chunkIndex={}, errorType={}, elapsedMs={}",
                    tenantId, audioRef, chunk.chunkIndex(), exception.getClass().getSimpleName(),
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt));
            throw new AudioSummaryDownloadException(AUDIO_STREAM_FAILED);
        }
    }
    private static String encode(String value) { return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20"); }
}
