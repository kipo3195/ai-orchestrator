package com.ucware.ai_orchestrator.messageaudiosummary.controller;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.WebAsyncTask;
import com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryDownloadException;
import com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryDownloadService;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryExecutionResult.Chunk;
import com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.config.AudioSummaryDownloadProperties;
import static com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryDownloadException.Code.AUDIO_STREAM_FAILED;

@RestController
@RequestMapping("/api/${api.version}/message-audio-summaries")
public class AudioSummaryDownloadController {
    private static final Logger logger = LoggerFactory.getLogger(AudioSummaryDownloadController.class);
    private final AudioSummaryDownloadService service;
    private final ObjectMapper mapper;
    private final ThreadPoolTaskExecutor executor;
    private final AudioSummaryDownloadProperties properties;
    public AudioSummaryDownloadController(AudioSummaryDownloadService service, ObjectMapper mapper,
            @Qualifier("audioSummaryDownloadExecutor") ThreadPoolTaskExecutor executor,
            AudioSummaryDownloadProperties properties) {
        this.service = service; this.mapper = mapper; this.executor = executor; this.properties = properties;
    }

    @GetMapping("/{audioRef}/stream")
    public WebAsyncTask<Void> download(@RequestHeader("X-Tenant-Id") String tenantId,
            @RequestHeader("X-User-Id") String userId, @PathVariable String audioRef, HttpServletResponse response) {
        logger.info("Audio download request received. method=GET, tenantId={}, audioRef={}", tenantId, audioRef);
        var session = service.prepare(tenantId, userId, audioRef);
        var task = new WebAsyncTask<Void>(properties.streamTimeout().toMillis(), executor, () -> {
            String boundary = "audio-" + UUID.randomUUID();
            response.setStatus(200);
            response.setContentType("multipart/mixed; boundary=" + boundary);
            response.setHeader("Cache-Control", "no-store");
            response.setHeader("X-Accel-Buffering", "no");
            service.stream(session, new MultipartSink(response.getOutputStream(), boundary, mapper));
            return null;
        });
        task.onTimeout(() -> {
            session.cancel();
            if (!response.isCommitted()) { throw new AudioSummaryDownloadException(AUDIO_STREAM_FAILED); }
            return null;
        });
        task.onError(() -> {
            session.cancel();
            if (!response.isCommitted()) { throw new AudioSummaryDownloadException(AUDIO_STREAM_FAILED); }
            return null;
        });
        task.onCompletion(session::cancel);
        return task;
    }

    static final class MultipartSink implements AudioSummaryDownloadService.Sink {
        private final OutputStream output;
        private final String boundary;
        private final ObjectMapper mapper;
        private boolean audioPartOpen;
        MultipartSink(OutputStream output, String boundary, ObjectMapper mapper) {
            this.output = output; this.boundary = boundary; this.mapper = mapper;
        }
        private void text(String value) throws IOException { output.write(value.getBytes(StandardCharsets.UTF_8)); }
        private void event(Map<String, Object> event) throws IOException {
            if (audioPartOpen) { text("\r\n"); audioPartOpen = false; }
            text("--" + boundary + "\r\nContent-Type: application/json\r\n\r\n");
            output.write(mapper.writeValueAsBytes(event));
            text("\r\n"); output.flush();
        }
        @Override public void metadata(String audioRef, int totalChunks) throws IOException {
            event(Map.of("type", "METADATA", "schemaVersion", 2, "audioRef", audioRef, "totalChunks", totalChunks));
        }
        @Override public void chunk(Chunk chunk, InputStream input) throws IOException {
            if (chunk.format() == null || chunk.format().isBlank()
                    || chunk.format().chars().anyMatch(c -> c < 0x20 || c > 0x7e)) {
                throw new AudioSummaryDownloadException(AUDIO_STREAM_FAILED);
            }
            text("--" + boundary + "\r\nContent-Type: application/octet-stream\r\nX-Chunk-Index: " + chunk.chunkIndex()
                    + "\r\nX-Audio-Format: " + chunk.format()
                    + "\r\nX-Expected-Size: " + chunk.sizeBytes()
                    + "\r\nX-Duration-Ms: " + chunk.durationMs() + "\r\n\r\n");
            audioPartOpen = true;
            byte[] buffer = new byte[8192];
            long count = 0;
            while (true) {
                int read;
                try { read = input.read(buffer); }
                catch (IOException exception) { throw new AudioSummaryDownloadException(AUDIO_STREAM_FAILED); }
                if (read < 0) { break; }
                count += read;
                if (count > chunk.sizeBytes()) { throw new AudioSummaryDownloadException(AUDIO_STREAM_FAILED); }
                output.write(buffer, 0, read);
                output.flush();
            }
            if (count != chunk.sizeBytes()) { throw new AudioSummaryDownloadException(AUDIO_STREAM_FAILED); }
            text("\r\n"); audioPartOpen = false;
        }
        @Override public void chunkComplete(int index) throws IOException {
            event(Map.of("type", "CHUNK_COMPLETE", "chunkIndex", index));
        }
        @Override public void complete(int totalChunks) throws IOException {
            event(Map.of("type", "COMPLETE", "totalChunks", totalChunks)); close();
        }
        @Override public void error(String code, int index, int retries, int lastCompleted) throws IOException {
            String title = switch (code) {
                case "CHUNK_WAIT_EXHAUSTED" -> "Audio chunk wait exhausted";
                case "AUDIO_STREAM_FAILED" -> "Audio stream failed";
                default -> throw new IllegalArgumentException("Unknown audio download error code");
            };
            String detail = switch (code) {
                case "CHUNK_WAIT_EXHAUSTED" -> "Audio chunk wait limit exceeded";
                case "AUDIO_STREAM_FAILED" -> "Audio download could not be completed";
                default -> throw new IllegalArgumentException("Unknown audio download error code");
            };
            event(Map.of("type", "ERROR", "errorType", "orchestrator:" + code.toLowerCase(Locale.ROOT).replace('_', '-'),
                    "title", title, "detail", detail, "code", code, "chunkIndex", index,
                    "retryCount", retries, "lastCompletedChunkIndex", lastCompleted)); close();
        }
        private void close() throws IOException { text("--" + boundary + "--\r\n"); output.flush(); }
    }
}
