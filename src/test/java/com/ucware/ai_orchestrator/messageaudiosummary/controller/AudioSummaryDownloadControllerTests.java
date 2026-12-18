package com.ucware.ai_orchestrator.messageaudiosummary.controller;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryDownloadException;
import com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryDownloadException.Code;
import com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryDownloadService;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryExecutionResult.Chunk;
import com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.config.AudioSummaryDownloadConfiguration;
import com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.config.AudioSummaryDownloadProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@WebMvcTest(value = AudioSummaryDownloadController.class, properties = "api.version=v1")
@Import(AudioSummaryDownloadConfiguration.class)
@EnableConfigurationProperties(AudioSummaryDownloadProperties.class)
class AudioSummaryDownloadControllerTests {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @MockitoBean AudioSummaryDownloadService service;
    private static final String PATH = "/api/v1/message-audio-summaries/audio-1/stream";

    @ParameterizedTest
    @CsvSource({"AUDIO_NOT_FOUND,404", "AUDIO_NOT_READY,409", "CHUNK_WAIT_EXHAUSTED,503", "AUDIO_STREAM_FAILED,503"})
    void errorsUseHttpStatusAndStableProblemType(Code code, int status) throws Exception {
        when(service.prepare("t", "u", "audio-1")).thenThrow(new AudioSummaryDownloadException(code));
        mvc.perform(get(PATH).header("X-Tenant-Id", "t").header("X-User-Id", "u"))
                .andExpect(status().is(status)).andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").doesNotExist()).andExpect(jsonPath("$.title").isNotEmpty())
                .andExpect(jsonPath("$.detail").isNotEmpty()).andExpect(jsonPath("$.code").value(code.name()))
                .andExpect(jsonPath("$.type").value("orchestrator:" + code.name().toLowerCase().replace('_', '-')));
    }
    @Test void missingIdentityHeaderIsProblem400() throws Exception {
        mvc.perform(get(PATH).header("X-Tenant-Id", "t")).andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").doesNotExist())
                .andExpect(jsonPath("$.type").value("orchestrator:invalid-audio-download-request"))
                .andExpect(jsonPath("$.title").value("Bad Request"))
                .andExpect(jsonPath("$.detail").value("Invalid audio download request"))
                .andExpect(jsonPath("$.code").value("INVALID_AUDIO_DOWNLOAD_REQUEST"));
        verifyNoInteractions(service);
    }
    @ParameterizedTest
    @CsvSource({
            "CHUNK_WAIT_EXHAUSTED,Audio chunk wait exhausted,Audio chunk wait limit exceeded",
            "AUDIO_STREAM_FAILED,Audio stream failed,Audio download could not be completed"
    })
    void streamErrorIncludesStableTypeAndDescription(String code, String title, String detail) throws Exception {
        var session = mock(AudioSummaryDownloadService.Session.class);
        when(service.prepare("t", "u", "audio-1")).thenReturn(session);
        doAnswer(i -> {
            var sink = i.getArgument(1, AudioSummaryDownloadService.Sink.class);
            sink.metadata("audio-1", 2);
            sink.error(code, 1, 0, 0);
            return null;
        }).when(service).stream(eq(session), any());
        var pending = mvc.perform(get(PATH).header("X-Tenant-Id", "t").header("X-User-Id", "u"))
                .andExpect(request().asyncStarted()).andReturn();
        var response = mvc.perform(asyncDispatch(pending)).andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("multipart/mixed")).andReturn().getResponse();
        String boundary = response.getContentType().split("boundary=")[1];
        String body = response.getContentAsString();
        var parts = body.split(java.util.regex.Pattern.quote("--" + boundary));
        assertThat(parts).hasSize(4);
        assertThat(parts[2]).startsWith("\r\nContent-Type: application/json\r\n\r\n");
        var error = mapper.readTree(parts[2].substring(parts[2].indexOf("\r\n\r\n") + 4).trim());
        assertThat(error.path("type").asText()).isEqualTo("ERROR");
        assertThat(error.path("errorType").asText()).isEqualTo("orchestrator:" + code.toLowerCase().replace('_', '-'));
        assertThat(error.path("title").asText()).isEqualTo(title);
        assertThat(error.path("detail").asText()).isEqualTo(detail);
        assertThat(error.path("code").asText()).isEqualTo(code);
        assertThat(error.path("chunkIndex").asInt()).isEqualTo(1);
        assertThat(error.path("retryCount").asInt()).isZero();
        assertThat(error.path("lastCompletedChunkIndex").asInt()).isZero();
        assertThat(error.has("status")).isFalse();
        assertThat(body).endsWith("--" + boundary + "--\r\n").doesNotContain("\"type\":\"COMPLETE\"");
    }
    @Test void streamsBinaryAndExplicitCompletion() throws Exception {
        var session = mock(AudioSummaryDownloadService.Session.class);
        when(service.prepare("t", "u", "audio-1")).thenReturn(session);
        doAnswer(i -> {
            var sink = i.getArgument(1, AudioSummaryDownloadService.Sink.class);
            sink.metadata("audio-1", 2);
            sink.chunk(new Chunk(0, "file", "wav", 1200, 3, Instant.now().plusSeconds(60)),
                    new ByteArrayInputStream(new byte[]{65, 0, 66}));
            sink.chunkComplete(0);
            sink.chunk(new Chunk(1, "file-1", "mp3", 800, 2, Instant.now().plusSeconds(60)),
                    new ByteArrayInputStream(new byte[]{67, 68}));
            sink.chunkComplete(1); sink.complete(2); return null;
        }).when(service).stream(eq(session), any());
        var pending = mvc.perform(get(PATH).header("X-Tenant-Id", "t").header("X-User-Id", "u"))
                .andExpect(request().asyncStarted()).andReturn();
        var response = mvc.perform(asyncDispatch(pending)).andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("multipart/mixed"))
                .andExpect(header().string("Cache-Control", "no-store")).andReturn().getResponse();
        var body = response.getContentAsString();
        assertThat(body).contains("METADATA", "CHUNK_COMPLETE", "COMPLETE")
                .doesNotContain("CHUNK_METADATA");
        String boundary = response.getContentType().split("boundary=")[1];
        var parts = body.split(java.util.regex.Pattern.quote("--" + boundary));
        // Empty preamble, metadata, two binary/completion pairs, terminal completion, closing boundary.
        assertThat(parts).hasSize(8);
        assertThat(parts[1]).contains("application/json", "\"schemaVersion\":2", "\"totalChunks\":2");
        assertThat(parts[2]).isEqualTo("\r\nContent-Type: application/octet-stream\r\nX-Chunk-Index: 0"
                + "\r\nX-Audio-Format: wav\r\nX-Expected-Size: 3\r\nX-Duration-Ms: 1200\r\n\r\nA\u0000B\r\n");
        assertThat(parts[3]).contains("CHUNK_COMPLETE", "\"chunkIndex\":0");
        assertThat(parts[4]).isEqualTo("\r\nContent-Type: application/octet-stream\r\nX-Chunk-Index: 1"
                + "\r\nX-Audio-Format: mp3\r\nX-Expected-Size: 2\r\nX-Duration-Ms: 800\r\n\r\nCD\r\n");
        assertThat(parts[5]).contains("CHUNK_COMPLETE", "\"chunkIndex\":1");
        assertThat(parts[6]).contains("\"type\":\"COMPLETE\"", "\"totalChunks\":2");
        assertThat(body).endsWith("--" + boundary + "--\r\n");
    }
    @ParameterizedTest
    @ValueSource(strings = {"wav\r\nX-Injected: yes", "wav\nX-Injected: yes", "wav\u0000"})
    void invalidFormatCannotInjectBinaryPartHeaders(String format) throws Exception {
        var session = mock(AudioSummaryDownloadService.Session.class);
        when(service.prepare("t", "u", "audio-1")).thenReturn(session);
        doAnswer(i -> {
            var sink = i.getArgument(1, AudioSummaryDownloadService.Sink.class);
            sink.metadata("audio-1", 1);
            assertThatThrownBy(() -> sink.chunk(new Chunk(0, "f", format, 1, 1, Instant.now()),
                    new ByteArrayInputStream(new byte[]{65}))).isInstanceOf(AudioSummaryDownloadException.class);
            sink.error("AUDIO_STREAM_FAILED", 0, 0, -1); return null;
        }).when(service).stream(eq(session), any());
        var pending = mvc.perform(get(PATH).header("X-Tenant-Id", "t").header("X-User-Id", "u")).andReturn();
        var response = mvc.perform(asyncDispatch(pending)).andExpect(status().isOk()).andReturn().getResponse();
        assertThat(response.getContentAsString()).contains("AUDIO_STREAM_FAILED")
                .doesNotContain("X-Injected", "X-Audio-Format", "CHUNK_METADATA", "CHUNK_COMPLETE");
    }
    @Test void upstreamInterruptionProducesErrorPartAfterPartialBinary() throws Exception {
        var session = mock(AudioSummaryDownloadService.Session.class);
        when(service.prepare("t", "u", "audio-1")).thenReturn(session);
        doAnswer(i -> {
            var sink = i.getArgument(1, AudioSummaryDownloadService.Sink.class);
            sink.metadata("audio-1", 1);
            var broken = new InputStream() {
                int calls;
                @Override public int read() throws IOException { throw new IOException(); }
                @Override public int read(byte[] bytes) throws IOException {
                    if (calls++ == 0) { bytes[0] = 65; return 1; } throw new IOException();
                }
            };
            assertThatThrownBy(() -> sink.chunk(new Chunk(0, "f", "wav", 1, 3, Instant.now()), broken))
                    .isInstanceOf(AudioSummaryDownloadException.class);
            sink.error("AUDIO_STREAM_FAILED", 0, 0, -1); return null;
        }).when(service).stream(eq(session), any());
        var pending = mvc.perform(get(PATH).header("X-Tenant-Id", "t").header("X-User-Id", "u")).andReturn();
        var result = mvc.perform(asyncDispatch(pending)).andExpect(status().isOk()).andReturn();
        assertThat(result.getResponse().getContentAsString()).contains("A\r\n--", "AUDIO_STREAM_FAILED", "lastCompletedChunkIndex",
                        "X-Chunk-Index: 0\r\nX-Audio-Format: wav\r\nX-Expected-Size: 3\r\nX-Duration-Ms: 1\r\n\r\n")
                .doesNotContain("CHUNK_METADATA", "CHUNK_COMPLETE", "\"type\":\"COMPLETE\"");
    }
}
