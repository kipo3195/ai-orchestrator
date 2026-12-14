package com.ucware.ai_orchestrator.messageaudiosummary.application;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryChunkGateway;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryDownloadQuery;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryDownloadQuery.Snapshot;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryExecutionResult.Chunk;
import static com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryDownloadException.Code.*;

class AudioSummaryDownloadServiceTests {
    private final AudioSummaryDownloadQuery query = mock(AudioSummaryDownloadQuery.class);
    private final AudioSummaryChunkGateway gateway = mock(AudioSummaryChunkGateway.class);
    private final AudioSummaryDownloadService.Pause pause = mock(AudioSummaryDownloadService.Pause.class);
    private final AudioSummaryDownloadService.Sink sink = mock(AudioSummaryDownloadService.Sink.class);
    private final Instant now = Instant.parse("2026-12-14T00:00:00Z");
    private final AudioSummaryDownloadService service = new AudioSummaryDownloadService(query, gateway,
            Clock.fixed(now, ZoneOffset.UTC), pause);
    private Chunk chunk(int index) { return new Chunk(index, "file-" + index, "wav", 100, 1, now.plusSeconds(60)); }
    private Snapshot snapshot(int total, Chunk chunk) { return new Snapshot("g", "e", total, false, chunk); }
    private void initial(Snapshot snapshot) { when(query.find("t", "u", "a", 0)).thenReturn(Optional.of(snapshot)); }

    @Test void scriptNotReadyFailsImmediatelyWithoutRetry() throws Exception {
        initial(snapshot(0, null));
        assertThatThrownBy(() -> service.prepare("t", "u", "a"))
                .isInstanceOfSatisfying(AudioSummaryDownloadException.class, e -> assertThat(e.code()).isEqualTo(AUDIO_NOT_READY));
        verifyNoInteractions(pause, gateway);
    }
    @Test void missingOrUnauthorizedAudioReturnsNotFound() {
        when(query.find("t", "u", "a", 0)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.prepare("t", "u", "a"))
                .isInstanceOfSatisfying(AudioSummaryDownloadException.class, e -> assertThat(e.code()).isEqualTo(AUDIO_NOT_FOUND));
    }
    @Test void databaseAndGenerationFailureAreGeneralErrors() {
        when(query.find("t", "u", "a", 0)).thenThrow(new IllegalStateException("db"));
        assertThatThrownBy(() -> service.prepare("t", "u", "a"))
                .isInstanceOfSatisfying(AudioSummaryDownloadException.class, e -> assertThat(e.code()).isEqualTo(AUDIO_STREAM_FAILED));
        reset(query);
        initial(new Snapshot("g", "e", 1, true, null));
        assertThatThrownBy(() -> service.prepare("t", "u", "a"))
                .isInstanceOfSatisfying(AudioSummaryDownloadException.class, e -> assertThat(e.code()).isEqualTo(AUDIO_STREAM_FAILED));
    }
    @Test void fiveChunksAreDownloadedSequentiallyAndWaitBetweenIndexes() throws Exception {
        initial(snapshot(5, chunk(0)));
        for (int i = 1; i < 5; i++) { when(query.find("t", "u", "a", i)).thenReturn(Optional.of(snapshot(5, chunk(i)))); }
        when(gateway.open(anyString(), anyString(), any())).thenAnswer(i -> new ByteArrayInputStream(new byte[]{1}));
        service.stream(service.prepare("t", "u", "a"), sink);
        var order = inOrder(gateway, sink, pause);
        order.verify(sink).metadata("a", 5);
        for (int i = 0; i < 5; i++) {
            if (i > 0) { order.verify(pause).await(Duration.ofSeconds(1)); }
            order.verify(gateway).open("t", "a", chunk(i));
            order.verify(sink).chunk(eq(chunk(i)), any());
            order.verify(sink).chunkComplete(i);
        }
        order.verify(sink).complete(5);
        verify(sink, never()).error(anyString(), anyInt(), anyInt(), anyInt());
    }
    @Test void sixthLookupCanSucceedAndRetryBudgetResetsPerIndex() throws Exception {
        initial(snapshot(3, chunk(0)));
        for (int i = 1; i < 3; i++) {
            when(query.find("t", "u", "a", i)).thenReturn(Optional.of(snapshot(3, null)),
                    Optional.of(snapshot(3, null)), Optional.of(snapshot(3, null)), Optional.of(snapshot(3, null)),
                    Optional.of(snapshot(3, null)), Optional.of(snapshot(3, chunk(i))));
        }
        when(gateway.open(anyString(), anyString(), any())).thenAnswer(i -> new ByteArrayInputStream(new byte[]{1}));
        service.stream(service.prepare("t", "u", "a"), sink);
        verify(sink).complete(3);
        verify(query, times(6)).find("t", "u", "a", 1);
        verify(query, times(6)).find("t", "u", "a", 2);
        verify(pause, times(12)).await(Duration.ofSeconds(1));
    }
    @Test void missingIndexStopsAfterFiveRetriesWithoutSkippingAhead() throws Exception {
        initial(snapshot(3, chunk(0)));
        when(query.find("t", "u", "a", 1)).thenReturn(Optional.of(snapshot(3, null)));
        when(gateway.open(anyString(), anyString(), any())).thenReturn(new ByteArrayInputStream(new byte[]{1}));
        service.stream(service.prepare("t", "u", "a"), sink);
        verify(query, times(6)).find("t", "u", "a", 1);
        verify(query, never()).find("t", "u", "a", 2);
        verify(sink).error("CHUNK_WAIT_EXHAUSTED", 1, 5, 0);
        verify(sink, never()).complete(anyInt());
        verify(pause, times(6)).await(Duration.ofSeconds(1));
    }
    @Test void firstChunkCanWaitButScriptCannot() throws Exception {
        initial(snapshot(1, null));
        var session = service.prepare("t", "u", "a");
        when(query.find("t", "u", "a", 0)).thenReturn(Optional.of(snapshot(1, chunk(0))));
        when(gateway.open(anyString(), anyString(), any())).thenReturn(new ByteArrayInputStream(new byte[]{1}));
        service.stream(session, sink);
        verify(pause).await(Duration.ofSeconds(1));
        verify(sink).complete(1);
    }
    @Test void closingFailedUpstreamDoesNotConfirmChunkOrRetry() throws Exception {
        initial(snapshot(1, chunk(0)));
        var input = mock(java.io.InputStream.class);
        doThrow(new IOException()).when(input).close();
        when(gateway.open(anyString(), anyString(), any())).thenReturn(input);
        service.stream(service.prepare("t", "u", "a"), sink);
        verify(sink).error("AUDIO_STREAM_FAILED", 0, 0, -1);
        verify(sink, never()).chunkComplete(anyInt());
        verifyNoInteractions(pause);
    }
    @Test void databaseFailureDuringRetryStopsImmediately() throws Exception {
        initial(snapshot(2, chunk(0)));
        when(gateway.open(anyString(), anyString(), any())).thenReturn(new ByteArrayInputStream(new byte[]{1}));
        when(query.find("t", "u", "a", 1)).thenReturn(Optional.of(snapshot(2, null)))
                .thenThrow(new IllegalStateException("db"));
        service.stream(service.prepare("t", "u", "a"), sink);
        verify(sink).error("AUDIO_STREAM_FAILED", 1, 1, 0);
        verify(query, times(2)).find("t", "u", "a", 1);
    }
    @Test void laterGenerationFailureStopsWithoutDownload() throws Exception {
        initial(snapshot(2, chunk(0)));
        when(gateway.open(anyString(), anyString(), any())).thenReturn(new ByteArrayInputStream(new byte[]{1}));
        when(query.find("t", "u", "a", 1)).thenReturn(Optional.of(new Snapshot("g", "e", 2, true, null)));
        service.stream(service.prepare("t", "u", "a"), sink);
        verify(sink).error("AUDIO_STREAM_FAILED", 1, 0, 0);
        verify(gateway, times(1)).open(anyString(), anyString(), any());
    }
    @Test void expiredChunkDoesNotRetryOrDownload() throws Exception {
        initial(snapshot(1, new Chunk(0, "file", "wav", 1, 1, now)));
        service.stream(service.prepare("t", "u", "a"), sink);
        verify(sink).error("AUDIO_STREAM_FAILED", 0, 0, -1);
        verifyNoInteractions(pause, gateway);
    }
    @Test void omniFailureDoesNotRetry() throws Exception {
        initial(snapshot(1, chunk(0)));
        when(gateway.open(anyString(), anyString(), any())).thenThrow(new IllegalStateException());
        service.stream(service.prepare("t", "u", "a"), sink);
        verify(sink).error("AUDIO_STREAM_FAILED", 0, 0, -1);
        verifyNoInteractions(pause);
        verify(gateway).open(anyString(), anyString(), any());
    }
    @Test void changedGenerationAndLaterFailureStopStream() throws Exception {
        initial(snapshot(2, chunk(0)));
        when(gateway.open(anyString(), anyString(), any())).thenAnswer(i -> new ByteArrayInputStream(new byte[]{1}));
        when(query.find("t", "u", "a", 1)).thenReturn(Optional.of(new Snapshot("other", "e", 2, false, chunk(1))));
        service.stream(service.prepare("t", "u", "a"), sink);
        verify(sink).error("AUDIO_STREAM_FAILED", 1, 0, 0);
    }
    @Test void disconnectedIngressStopsWithoutFurtherCallsOrErrorWrites() throws Exception {
        initial(snapshot(2, chunk(0)));
        var input = spy(new ByteArrayInputStream(new byte[]{1}));
        when(gateway.open(anyString(), anyString(), any())).thenReturn(input);
        doThrow(new IOException("disconnected")).when(sink).chunk(any(), any());
        assertThatThrownBy(() -> service.stream(service.prepare("t", "u", "a"), sink)).isInstanceOf(IOException.class);
        verify(input).close();
        verify(query, never()).find("t", "u", "a", 1);
        verify(sink, never()).error(anyString(), anyInt(), anyInt(), anyInt());
    }
    @Test void cancellationClosesUpstreamAndPreventsNextIndex() throws Exception {
        initial(snapshot(2, chunk(0)));
        var input = spy(new ByteArrayInputStream(new byte[]{1}));
        when(gateway.open(anyString(), anyString(), any())).thenReturn(input);
        var session = service.prepare("t", "u", "a");
        doAnswer(i -> { session.cancel(); return null; }).when(sink).chunk(any(), any());
        service.stream(session, sink);
        assertThat(Thread.currentThread().isInterrupted()).isFalse();
        verify(input, atLeastOnce()).close();
        verify(query, never()).find("t", "u", "a", 1);
        verify(sink, never()).complete(anyInt());
    }
}
