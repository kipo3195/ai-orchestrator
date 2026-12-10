package com.ucware.ai_orchestrator.messageaudiosummary.controller;

import com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryRequestException;
import com.ucware.ai_orchestrator.messageaudiosummary.application.TestMessageAudioSummaryService.TestApiAccessDeniedException;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice(assignableTypes = {MessageAudioSummaryController.class, AudioSummaryExecutionResultController.class,
        TestMessageAudioSummaryController.class})
public class MessageAudioSummaryExceptionHandler {

    @ExceptionHandler({MethodArgumentNotValidException.class, HttpMessageNotReadableException.class,
            IllegalArgumentException.class, MissingRequestHeaderException.class})
    public ResponseEntity<ProblemDetail> invalidRequest(Exception exception) {
        return problem(HttpStatus.BAD_REQUEST, "Invalid message audio summary request");
    }

    @ExceptionHandler(AudioSummaryRequestException.class)
    public ResponseEntity<ProblemDetail> requestFailure(AudioSummaryRequestException exception) {
        return switch (exception.reason()) {
            case SOURCE_NOT_FOUND -> problem(HttpStatus.NOT_FOUND, "Message source not found");
            case TENANT_NOT_ALLOWED -> problem(HttpStatus.FORBIDDEN, "Message owner tenant scope is not allowed");
            case CONTRACT_CONFLICT -> problem(HttpStatus.CONFLICT, "Message audio summary request conflict");
            case SOURCE_UNAVAILABLE -> problem(HttpStatus.SERVICE_UNAVAILABLE, "Message source lookup is unavailable");
            case POLICY_UNAVAILABLE -> problem(HttpStatus.SERVICE_UNAVAILABLE, "Message audio summary policy is unavailable");
            case PERSISTENCE_UNAVAILABLE -> problem(HttpStatus.SERVICE_UNAVAILABLE, "Message audio summary storage is unavailable");
            case EXECUTION_NOT_FOUND -> problem(HttpStatus.NOT_FOUND, "Message audio summary execution not found");
        };
    }

    @ExceptionHandler(TestApiAccessDeniedException.class)
    public ResponseEntity<ProblemDetail> testAccessDenied() {
        return problem(HttpStatus.FORBIDDEN, "Test API access is not allowed");
    }

    private ResponseEntity<ProblemDetail> problem(HttpStatus status, String detail) {
        ProblemDetail body = ProblemDetail.forStatusAndDetail(status, detail);
        body.setTitle(status.getReasonPhrase());
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(body);
    }
}
