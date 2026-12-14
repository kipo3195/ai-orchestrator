package com.ucware.ai_orchestrator.messageaudiosummary.application;

import java.io.IOException;
import java.io.InputStream;
import java.io.FilterInputStream;
import java.util.concurrent.CancellationException;
import java.util.Optional;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryChunkGateway;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryDownloadQuery;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryDownloadQuery.Snapshot;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryExecutionResult.Chunk;
import static com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryDownloadException.Code.*;

@Service
public class AudioSummaryDownloadService {
    private static final Logger logger = LoggerFactory.getLogger(AudioSummaryDownloadService.class);
    private static final Duration RETRY_DELAY = Duration.ofSeconds(1);
    private static final int MAX_RETRIES = 5;
    private final AudioSummaryDownloadQuery query;
    private final AudioSummaryChunkGateway gateway;
    private final Clock clock;
    private final Pause pause;

    @org.springframework.beans.factory.annotation.Autowired
    public AudioSummaryDownloadService(AudioSummaryDownloadQuery query, AudioSummaryChunkGateway gateway) {
        this(query, gateway, Clock.systemUTC(), duration -> Thread.sleep(duration.toMillis()));
    }

    AudioSummaryDownloadService(AudioSummaryDownloadQuery query, AudioSummaryChunkGateway gateway,
            Clock clock, Pause pause) {
        this.query = query; this.gateway = gateway; this.clock = clock; this.pause = pause;
    }

    public Session prepare(String tenantId, String userId, String audioRef) {
        if (tenantId.isBlank() || userId.isBlank() || audioRef.isBlank()) {
            throw new IllegalArgumentException("Download identifiers must not be blank");
        }
        try {
            var first = lookup(tenantId, userId, audioRef, 0, 0)
                    .orElseThrow(() -> new AudioSummaryDownloadException(AUDIO_NOT_FOUND));
            if (first.failed()) { throw new AudioSummaryDownloadException(AUDIO_STREAM_FAILED); }
            if (first.totalChunks() == 0) { throw new AudioSummaryDownloadException(AUDIO_NOT_READY); }
            return new Session(tenantId, userId, audioRef, first);
        } catch (AudioSummaryDownloadException exception) {
            logger.warn("Audio download preparation rejected. tenantId={}, audioRef={}, code={}",
                    tenantId, audioRef, exception.code());
            throw exception;
        }
        catch (RuntimeException exception) {
            logger.warn("Audio download preparation failed. tenantId={}, audioRef={}, errorType={}",
                    tenantId, audioRef, exception.getClass().getSimpleName());
            throw new AudioSummaryDownloadException(AUDIO_STREAM_FAILED);
        }
    }

    public void stream(Session session, Sink sink) throws IOException {
        int index = 0;
        int retries = 0;
        int lastCompleted = -1;
        try {
            checkActive(session);
            sink.metadata(session.audioRef, session.first.totalChunks());
            for (; index < session.first.totalChunks(); index++) {
                retries = 0;
                if (index > 0) { waitForNext(session); }
                var snapshot = index == 0 ? session.first : load(session, index, retries);
                while (true) {
                    checkActive(session);
                    validate(session, snapshot);
                    if (snapshot.chunk() != null) { break; }
                    if (retries == MAX_RETRIES) { throw new AudioSummaryDownloadException(CHUNK_WAIT_EXHAUSTED); }
                    waitForNext(session);
                    retries++;
                    snapshot = load(session, index, retries);
                }
                var chunk = snapshot.chunk();
                if (!chunk.expiresAt().isAfter(clock.instant())) {
                    throw new AudioSummaryDownloadException(AUDIO_STREAM_FAILED);
                }
                try (var input = managed(gateway.open(session.tenantId, session.audioRef, chunk))) {
                    session.active.set(input);
                    checkActive(session);
                    sink.chunk(chunk, input);
                } finally { session.active.set(null); }
                checkActive(session);
                sink.chunkComplete(index);
                lastCompleted = index;
                logger.info("Audio download chunk completed. tenantId={}, audioRef={}, chunkIndex={}, sizeBytes={}",
                        session.tenantId, session.audioRef, index, chunk.sizeBytes());
            }
            checkActive(session);
            sink.complete(session.first.totalChunks());
            logger.info("Audio download completed. tenantId={}, audioRef={}, totalChunks={}",
                    session.tenantId, session.audioRef, session.first.totalChunks());
        } catch (CancellationException exception) {
            // Request timeout/completion already cancelled this connection.
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            session.cancel();
        } catch (RuntimeException exception) {
            if (!session.cancelled.get()) {
                var code = exception instanceof AudioSummaryDownloadException failure ? failure.code() : AUDIO_STREAM_FAILED;
                logger.warn("Audio download failed. tenantId={}, audioRef={}, chunkIndex={}, retryCount={}, code={}, errorType={}",
                        session.tenantId, session.audioRef, index, retries, code, exception.getClass().getSimpleName());
                sink.error(code.name(), index, retries, lastCompleted);
            }
        } finally { session.cancel(); }
    }

    private InputStream managed(InputStream input) {
        return new FilterInputStream(input) {
            private final AtomicBoolean closed = new AtomicBoolean();
            @Override public void close() {
                if (closed.compareAndSet(false, true)) {
                    try { super.close(); }
                    catch (IOException exception) { throw new AudioSummaryDownloadException(AUDIO_STREAM_FAILED); }
                }
            }
        };
    }

    private Snapshot load(Session session, int index, int retries) {
        return lookup(session.tenantId, session.userId, session.audioRef, index, retries)
                .orElseThrow(() -> new AudioSummaryDownloadException(AUDIO_STREAM_FAILED));
    }
    private Optional<Snapshot> lookup(String tenantId, String userId, String audioRef, int index, int retries) {
        var result = query.find(tenantId, userId, audioRef, index);
        if (result.isEmpty()) {
            logger.info("Audio download lookup result. tenantId={}, audioRef={}, chunkIndex={}, retryCount={}, found=false",
                    tenantId, audioRef, index, retries);
        } else {
            var snapshot = result.get();
            boolean present = snapshot.chunk() != null;
            boolean expired = present && !snapshot.chunk().expiresAt().isAfter(clock.instant());
            boolean ready = snapshot.totalChunks() > 0 && !snapshot.failed() && present && !expired;
            logger.info("Audio download lookup result. tenantId={}, audioRef={}, generationId={}, executionId={}, chunkIndex={}, retryCount={}, found=true, totalChunks={}, generationFailed={}, chunkPresent={}, chunkExpired={}, downloadReady={}",
                    tenantId, audioRef, snapshot.generationId(), snapshot.executionId(), index, retries,
                    snapshot.totalChunks(), snapshot.failed(), present, expired, ready);
        }
        return result;
    }
    private void validate(Session session, Snapshot snapshot) {
        if (snapshot.failed() || !snapshot.generationId().equals(session.first.generationId())
                || !snapshot.executionId().equals(session.first.executionId())
                || snapshot.totalChunks() != session.first.totalChunks()) {
            throw new AudioSummaryDownloadException(AUDIO_STREAM_FAILED);
        }
    }
    private void waitForNext(Session session) throws InterruptedException {
        checkActive(session); pause.await(RETRY_DELAY); checkActive(session);
    }
    private void checkActive(Session session) throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) { throw new InterruptedException(); }
        if (session.cancelled.get()) { throw new CancellationException(); }
    }
    @FunctionalInterface interface Pause { void await(Duration duration) throws InterruptedException; }
    public interface Sink {
        void metadata(String audioRef, int totalChunks) throws IOException;
        void chunk(Chunk chunk, InputStream input) throws IOException;
        void chunkComplete(int index) throws IOException;
        void complete(int totalChunks) throws IOException;
        void error(String code, int index, int retries, int lastCompleted) throws IOException;
    }
    public static final class Session {
        private final String tenantId;
        private final String userId;
        private final String audioRef;
        private final Snapshot first;
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private final AtomicReference<InputStream> active = new AtomicReference<>();
        private Session(String tenantId, String userId, String audioRef, Snapshot first) {
            this.tenantId = tenantId; this.userId = userId; this.audioRef = audioRef; this.first = first;
        }
        public void cancel() {
            cancelled.set(true);
            var input = active.getAndSet(null);
            if (input != null) { try { input.close(); } catch (IOException | RuntimeException ignored) { } }
        }
    }
}
