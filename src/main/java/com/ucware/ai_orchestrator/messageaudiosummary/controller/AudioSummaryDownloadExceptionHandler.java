package com.ucware.ai_orchestrator.messageaudiosummary.controller;

import java.net.URI;
import com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryDownloadException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice(assignableTypes = AudioSummaryDownloadController.class)
public class AudioSummaryDownloadExceptionHandler {
    @ExceptionHandler({IllegalArgumentException.class, MissingRequestHeaderException.class})
    public ResponseEntity<DownloadProblem> invalidRequest(Exception exception) {
        var body = new DownloadProblem(URI.create("orchestrator:invalid-audio-download-request"),
                HttpStatus.BAD_REQUEST.getReasonPhrase(), "Invalid audio download request", "INVALID_AUDIO_DOWNLOAD_REQUEST");
        return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_PROBLEM_JSON).body(body);
    }

    @ExceptionHandler(org.springframework.core.task.TaskRejectedException.class)
    public ResponseEntity<DownloadProblem> downloadBusy() {
        return downloadFailure(new AudioSummaryDownloadException(AudioSummaryDownloadException.Code.AUDIO_STREAM_FAILED));
    }

    @ExceptionHandler(AudioSummaryDownloadException.class)
    public ResponseEntity<DownloadProblem> downloadFailure(AudioSummaryDownloadException exception) {
        HttpStatus status = switch (exception.code()) {
            case AUDIO_NOT_FOUND -> HttpStatus.NOT_FOUND;
            case AUDIO_NOT_READY -> HttpStatus.CONFLICT;
            case CHUNK_WAIT_EXHAUSTED, AUDIO_STREAM_FAILED -> HttpStatus.SERVICE_UNAVAILABLE;
        };
        String detail = switch (exception.code()) {
            case AUDIO_NOT_FOUND -> "Requested audio is not available for this recipient";
            case AUDIO_NOT_READY -> "Audio script is not ready";
            case CHUNK_WAIT_EXHAUSTED -> "Audio chunk wait limit exceeded";
            case AUDIO_STREAM_FAILED -> "Audio download could not be completed";
        };
        var body = new DownloadProblem(
                URI.create("orchestrator:" + exception.code().name().toLowerCase(java.util.Locale.ROOT).replace('_', '-')),
                status.getReasonPhrase(), detail, exception.code().name());
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(body);
    }

    private record DownloadProblem(URI type, String title, String detail, String code) { }
}
