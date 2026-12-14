package com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.client;

import static org.assertj.core.api.Assertions.*;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import com.ucware.ai_orchestrator.global.infrastructure.http.ServiceApiKeyProperties;
import com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryDownloadException;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryExecutionResult.Chunk;
import com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.config.AudioSummaryAiProperties;
import com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.config.AudioSummaryDownloadProperties;

class OmniAiAudioSummaryChunkClientTests {
    private HttpServer server;
    private URI base;
    private final Chunk chunk = new Chunk(0, "file/ref", "wav", 1, 3, Instant.now().plusSeconds(60));
    @BeforeEach void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start(); base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }
    @AfterEach void stop() { server.stop(0); }
    private OmniAiAudioSummaryChunkClient client(String path) {
        return new OmniAiAudioSummaryChunkClient(new AudioSummaryDownloadProperties(base, path,
                Duration.ofSeconds(1), Duration.ofMillis(100), Duration.ofSeconds(2), 1),
                new AudioSummaryAiProperties(base, null, null, null, null, 0),
                new ServiceApiKeyProperties(null, new ServiceApiKeyProperties.ApiKey("X-API-Key", "test-secret")));
    }
    @Test void downloadsBinaryWithEncodedIdentifiersTenantAndExistingApiKey() throws Exception {
        var received = new AtomicReference<String>();
        server.createContext("/", exchange -> {
            received.set(exchange.getRequestMethod() + " " + exchange.getRequestURI().getRawPath()
                    + " " + exchange.getRequestHeaders().getFirst("X-Tenant-Id")
                    + " " + exchange.getRequestHeaders().getFirst("X-API-Key"));
            exchange.getResponseHeaders().set("Content-Type", "audio/wav");
            exchange.sendResponseHeaders(200, 3); exchange.getResponseBody().write(new byte[]{0, 1, 2}); exchange.close();
        });
        try (var input = client("/audio/{audioRef}/chunks/{chunkIndex}").open("tenant", "a/b", chunk)) {
            assertThat(input.readAllBytes()).containsExactly(0, 1, 2);
        }
        assertThat(received.get()).isEqualTo("GET /audio/a%2Fb/chunks/0 tenant test-secret");
    }
    @Test void chunkRefTemplateIsSupported() throws Exception {
        var path = new AtomicReference<String>();
        server.createContext("/", exchange -> {
            path.set(exchange.getRequestURI().getRawPath());
            exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
            exchange.sendResponseHeaders(200, 3); exchange.getResponseBody().write(new byte[]{1, 2, 3}); exchange.close();
        });
        try (var input = client("/files/{chunkRef}").open("t", "a", chunk)) { assertThat(input.readAllBytes()).hasSize(3); }
        assertThat(path.get()).isEqualTo("/files/file%2Fref");
    }
    @ParameterizedTest @ValueSource(ints = {404, 409, 500, 302, 206})
    void errorsAndRedirectsAreNotRetried(int status) {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/", exchange -> {
            calls.incrementAndGet(); exchange.getResponseHeaders().set("Location", base + "/other");
            exchange.sendResponseHeaders(status, -1); exchange.close();
        });
        assertThatThrownBy(() -> client("/files/{chunkRef}").open("t", "a", chunk)).isInstanceOf(AudioSummaryDownloadException.class);
        assertThat(calls.get()).isEqualTo(1);
    }
    @Test void nonAudioContentAndIncorrectLengthAreRejected() {
        server.createContext("/json", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, 3); exchange.getResponseBody().write(new byte[]{1, 2, 3}); exchange.close();
        });
        server.createContext("/length", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "audio/wav");
            exchange.sendResponseHeaders(200, 2); exchange.getResponseBody().write(new byte[]{1, 2}); exchange.close();
        });
        assertThatThrownBy(() -> client("/json/{chunkRef}").open("t", "a", chunk)).isInstanceOf(AudioSummaryDownloadException.class);
        assertThatThrownBy(() -> client("/length/{chunkRef}").open("t", "a", chunk)).isInstanceOf(AudioSummaryDownloadException.class);
    }
    @Test void stalledBodyHasReadTimeout() throws Exception {
        server.createContext("/", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "audio/wav");
            exchange.sendResponseHeaders(200, 3); exchange.getResponseBody().flush();
            try { Thread.sleep(300); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            exchange.close();
        });
        try (var input = client("/files/{chunkRef}").open("t", "a", chunk)) {
            assertThatThrownBy(input::read).isInstanceOf(java.net.SocketTimeoutException.class);
        }
    }
}
