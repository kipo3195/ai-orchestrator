package com.ucware.ai_orchestrator.messageaudiosummary.application;

public class AudioSummaryDownloadException extends RuntimeException {
    public enum Code { AUDIO_NOT_FOUND, AUDIO_NOT_READY, CHUNK_WAIT_EXHAUSTED, AUDIO_STREAM_FAILED }
    private final Code code;
    public AudioSummaryDownloadException(Code code) { super(code.name()); this.code = code; }
    public Code code() { return code; }
}
