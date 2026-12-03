package com.ucware.ai_orchestrator.messageaudiosummary.application;

public class AudioSummaryRequestException extends RuntimeException {

    public enum Reason {
        SOURCE_NOT_FOUND, TENANT_NOT_ALLOWED, CONTRACT_CONFLICT, SOURCE_UNAVAILABLE,
        POLICY_UNAVAILABLE, PERSISTENCE_UNAVAILABLE
    }

    private final Reason reason;

    public AudioSummaryRequestException(Reason reason) {
        this(reason, null);
    }

    public AudioSummaryRequestException(Reason reason, Throwable cause) {
        super(reason.name(), cause);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
